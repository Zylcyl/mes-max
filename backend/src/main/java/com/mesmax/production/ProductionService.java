package com.mesmax.production;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.mesmax.board.LiveState;
import com.mesmax.board.MachineStateRegistry;
import com.mesmax.common.BizException;
import com.mesmax.common.CodeGen;
import com.mesmax.common.UserContext;
import com.mesmax.entity.*;
import com.mesmax.mapper.*;
import com.mesmax.quality.QcInspectionTemplates;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 生产执行核心服务。
 *
 * <p>集中承载四件事，避免业务规则散落到各个 Controller：
 * <ol>
 *   <li><b>工单展开</b>：按工艺路线生成工序任务，并把定额工时与 NC 程序号「快照」下来 ——
 *       后续修改工艺路线不会影响已在制的工单（这一设计取自 industry4.0-mes 的三层定额体系）。</li>
 *   <li><b>有限产能排产</b>：JobShop 模型，按「机台队列 + 加权优先级插单」排产。</li>
 *   <li><b>报工闭环</b>：报工 → 工序任务 → 订单 数量三级联动，并同步写追溯记录。</li>
 *   <li><b>齐套校验</b>：按 BOM 折算毛坯与标准件需求，对比库存给出齐套结论。</li>
 * </ol>
 */
@Service
public class ProductionService {

    private final ProdOrderMapper orderMapper;
    private final ProdOrderStepMapper stepMapper;
    private final ProdDispatchMapper dispatchMapper;
    private final ProdTaskReportMapper reportMapper;
    private final ProdMachineStatusLogMapper statusLogMapper;
    private final ProdStopRecordMapper stopMapper;
    private final MdRoutingMapper routingMapper;
    private final MdRoutingStepMapper routingStepMapper;
    private final MdBomMapper bomMapper;
    private final MdBomItemMapper bomItemMapper;
    private final MdMaterialMapper materialMapper;
    private final MdMachineMapper machineMapper;
    private final MdEmployeeMapper employeeMapper;
    private final MdShiftMapper shiftMapper;
    private final TraceSnMapper snMapper;
    private final TraceLogMapper traceLogMapper;
    private final ToolLedgerMapper toolMapper;
    private final QcInspectionMapper qcInspectionMapper;
    private final QcInspectionItemMapper qcInspectionItemMapper;
    private final MachineStateRegistry machineStateRegistry;

    public ProductionService(ProdOrderMapper orderMapper, ProdOrderStepMapper stepMapper,
                             ProdDispatchMapper dispatchMapper, ProdTaskReportMapper reportMapper,
                             ProdMachineStatusLogMapper statusLogMapper, ProdStopRecordMapper stopMapper,
                             MdRoutingMapper routingMapper, MdRoutingStepMapper routingStepMapper,
                             MdBomMapper bomMapper, MdBomItemMapper bomItemMapper,
                             MdMaterialMapper materialMapper, MdMachineMapper machineMapper,
                             MdEmployeeMapper employeeMapper, MdShiftMapper shiftMapper,
                             TraceSnMapper snMapper, TraceLogMapper traceLogMapper,
                             ToolLedgerMapper toolMapper, QcInspectionMapper qcInspectionMapper,
                             QcInspectionItemMapper qcInspectionItemMapper,
                             MachineStateRegistry machineStateRegistry) {
        this.orderMapper = orderMapper;
        this.stepMapper = stepMapper;
        this.dispatchMapper = dispatchMapper;
        this.reportMapper = reportMapper;
        this.statusLogMapper = statusLogMapper;
        this.stopMapper = stopMapper;
        this.routingMapper = routingMapper;
        this.routingStepMapper = routingStepMapper;
        this.bomMapper = bomMapper;
        this.bomItemMapper = bomItemMapper;
        this.materialMapper = materialMapper;
        this.machineMapper = machineMapper;
        this.employeeMapper = employeeMapper;
        this.shiftMapper = shiftMapper;
        this.snMapper = snMapper;
        this.traceLogMapper = traceLogMapper;
        this.toolMapper = toolMapper;
        this.qcInspectionMapper = qcInspectionMapper;
        this.qcInspectionItemMapper = qcInspectionItemMapper;
        this.machineStateRegistry = machineStateRegistry;
    }

    // ==================================================================
    //  1. 工单展开
    // ==================================================================

    /** 下达工单：状态置 RELEASED，并按工艺路线展开工序任务（幂等：已展开则跳过）。 */
    @Transactional
    public Map<String, Object> releaseOrder(Long orderId) {
        ProdOrder order = lockOrder(orderId);
        String status = order.getStatus() == null ? "PENDING" : order.getStatus();
        if ("CANCELED".equals(status) || "FINISHED".equals(status)) {
            throw new BizException(BizException.CONFLICT, "工单 " + order.getOrderNo() + " 已是「"
                    + status + "」状态，不能下达");
        }
        if ("HOLD".equals(status)) {
            throw new BizException(BizException.CONFLICT, "工单 " + order.getOrderNo() + " 已挂起，请先恢复后再下达");
        }
        if (!"PENDING".equals(status) && !"RELEASED".equals(status)
                && !"SCHEDULED".equals(status) && !"IN_PROGRESS".equals(status)) {
            throw new BizException(BizException.CONFLICT, "工单 " + order.getOrderNo() + " 当前状态为「"
                    + status + "」，不能下达");
        }
        Long exists = stepMapper.selectCount(new QueryWrapper<ProdOrderStep>().eq("order_id", orderId));
        int created = 0;
        if (exists == null || exists == 0) {
            created = expandSteps(order);
        }
        // 已在排产/生产中的工单不能被「下达」打回 RELEASED（否则现场进度会被状态回退覆盖）
        if ("PENDING".equals(status)) {
            order.setStatus("RELEASED");
            orderMapper.updateById(order);
        }
        return Map.of("orderNo", order.getOrderNo(), "createdSteps", created);
    }

    /** 按工艺路线展开工序任务；定额与程序号在此快照。 */
    @Transactional
    public int expandSteps(ProdOrder order) {
        if (order.getRoutingId() == null) throw new BizException("该订单未绑定工艺路线，无法展开工序");
        List<MdRoutingStep> route = routingStepMapper.selectList(new QueryWrapper<MdRoutingStep>()
                .eq("routing_id", order.getRoutingId()).orderByAsc("seq_no"));
        if (route.isEmpty()) throw new BizException("工艺路线下没有任何工序，请先维护工艺路线");

        LocalDateTime cursor = order.getPlanStart() == null ? LocalDateTime.now().plusHours(4) : order.getPlanStart();
        double qty = order.getPlanQty() == null ? 0 : order.getPlanQty().doubleValue();
        int n = 0;
        for (MdRoutingStep rs : route) {
            ProdOrderStep st = new ProdOrderStep();
            st.setOrderId(order.getId());
            st.setOrderNo(order.getOrderNo());
            st.setSeqNo(rs.getSeqNo());
            st.setProcId(rs.getProcId());
            st.setProcCode(rs.getProcCode());
            st.setProcName(rs.getProcName());
            st.setWcId(rs.getWcId());
            st.setWcName(rs.getWcName());
            st.setPlanQty(order.getPlanQty());
            st.setFinishedQty(BigDecimal.ZERO);
            st.setQualifiedQty(BigDecimal.ZERO);
            st.setDefectQty(BigDecimal.ZERO);
            st.setSetupTime(rs.getSetupTime());
            st.setPieceTime(rs.getPieceTime());
            st.setRunMinutes(BigDecimal.ZERO);
            st.setStopMinutes(BigDecimal.ZERO);
            st.setNcProgramNo(rs.getNcProgramNo());
            st.setNcProgramVer(rs.getNcProgramVer());
            st.setToolRequirement(rs.getToolRequirement());
            st.setIsKeyProc(rs.getIsKeyProc());
            st.setIsInspection(rs.getIsInspection());
            st.setPlanStart(cursor);
            double workMin = nz(rs.getSetupTime()) + nz(rs.getPieceTime()) * qty;
            st.setPlanEnd(cursor.plusMinutes(Math.max(45, Math.round(workMin))));
            st.setStatus("PENDING");
            cursor = st.getPlanEnd().plusMinutes(30);
            stepMapper.insert(st);
            n++;
        }
        // plan_end 是计划员录入的交期，展开工序时不能拿排产游标覆盖它；
        // 只有历史数据完全没有交期时才补一个兜底值
        if (order.getPlanEnd() == null) {
            order.setPlanEnd(cursor);
            orderMapper.updateById(order);
        }
        return n;
    }

    // ==================================================================
    //  2. 有限产能排产（JobShop）
    // ==================================================================

    /**
     * 自动排产：以待排任务的加权优先级降序，逐个投放到「最早空闲的可用机台」上。
     *
     * <p>算法本质是 list scheduling（启发式），对机加工这种单件小批、机台可用性差异大的场景，
     * 比尝试求最优解的代价低得多，且结果稳定可解释 —— 这是车间计划员真正需要的。
     */
    @Transactional
    public Map<String, Object> autoSchedule(LocalDateTime from, List<Long> orderIds) {
        LocalDateTime start = from == null ? LocalDateTime.now().plusMinutes(30) : from;

        QueryWrapper<ProdOrderStep> qw = new QueryWrapper<ProdOrderStep>()
                .in("status", List.of("PENDING", "DISPATCHED"))
                .orderByAsc("plan_start");
        if (orderIds != null && !orderIds.isEmpty()) qw.in("order_id", orderIds);
        List<ProdOrderStep> tasks = stepMapper.selectList(qw);

        Map<Long, ProdOrder> orderMap = new HashMap<>();
        for (ProdOrder o : orderMapper.selectList(null)) orderMap.put(o.getId(), o);

        tasks.sort(Comparator
                .comparingInt((ProdOrderStep s) -> {
                    ProdOrder o = orderMap.get(s.getOrderId());
                    return o == null || o.getPriorityScore() == null ? 0 : -o.getPriorityScore();
                })
                .thenComparing(ProdOrderStep::getPlanStart, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(ProdOrderStep::getSeqNo, Comparator.nullsLast(Comparator.naturalOrder())));

        // 不可用机台（离线 / 保养 / 报警）不参与排产；work_center_id 为空的机台无法归组，直接排除
        List<MdMachine> machines = machineMapper.selectList(null).stream()
                .filter(m -> m.getWorkCenterId() != null)
                .filter(m -> !"OFFLINE".equals(m.getStatus()) && !"MAINT".equals(m.getStatus())
                        && !"ALARM".equals(m.getStatus()))
                .toList();
        Map<Long, List<MdMachine>> byWc = machines.stream()
                .collect(Collectors.groupingBy(MdMachine::getWorkCenterId));
        Map<Long, LocalDateTime> cursor = new HashMap<>();
        machines.forEach(m -> cursor.put(m.getId(), start));
        // 同一工单的工序必须按顺序加工：记录每张工单上一道已排工序的结束时间
        Map<Long, LocalDateTime> orderReady = new HashMap<>();

        int scheduled = 0;
        int unassigned = 0;
        for (ProdOrderStep t : tasks) {
            List<MdMachine> candidates = byWc.getOrDefault(t.getWcId(), List.of());
            LocalDateTime ready = orderReady.getOrDefault(t.getOrderId(), start);
            MdMachine target = candidates.stream()
                    .min(Comparator.comparing(m -> {
                        LocalDateTime free = cursor.get(m.getId());
                        return free.isBefore(ready) ? ready : free;
                    }))
                    .orElse(null);
            if (target == null) {
                unassigned++;
                continue;
            }
            double workMin = nz(t.getSetupTime()) + nz(t.getPieceTime()) * nz(t.getPlanQty());
            LocalDateTime machineFree = cursor.get(target.getId());
            LocalDateTime begin = machineFree.isBefore(ready) ? ready : machineFree;
            t.setMachineId(target.getId());
            t.setMachineCode(target.getMacCode());
            t.setPlanStart(begin);
            t.setPlanEnd(begin.plusMinutes(Math.max(45, Math.round(workMin))));
            if ("PENDING".equals(t.getStatus())) t.setStatus("DISPATCHED");
            stepMapper.updateById(t);
            cursor.put(target.getId(), t.getPlanEnd().plusMinutes(20));
            orderReady.put(t.getOrderId(), t.getPlanEnd());
            scheduled++;
        }
        return Map.of("scheduled", scheduled, "unassigned", unassigned, "from", start.toString());
    }

    /** 机台负荷：返回 [机台 × 日] 的计划工时与已完工工时，用于负荷热力图。 */
    public List<Map<String, Object>> machineLoad(LocalDateTime from, LocalDateTime to) {
        List<ProdOrderStep> steps = stepMapper.selectList(new QueryWrapper<ProdOrderStep>()
                .ge("plan_start", from).le("plan_start", to));
        List<MdMachine> machines = machineMapper.selectList(new QueryWrapper<MdMachine>().orderByAsc("id"));
        Map<Long, List<ProdOrderStep>> byMachine = steps.stream()
                .filter(s -> s.getMachineId() != null)
                .collect(Collectors.groupingBy(ProdOrderStep::getMachineId));

        List<Map<String, Object>> result = new ArrayList<>();
        long days = Math.max(1, Duration.between(from, to).toDays() + 1);
        double dailyCapacity = 450.0; // 单机单班有效工作时间（分钟）

        for (MdMachine m : machines) {
            List<ProdOrderStep> list = byMachine.getOrDefault(m.getId(), List.of());
            double planMin = list.stream().mapToDouble(s -> nz(s.getSetupTime()) + nz(s.getPieceTime()) * nz(s.getPlanQty())).sum();
            double doneMin = list.stream().mapToDouble(s -> nz(s.getRunMinutes())).sum();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("machineId", m.getId());
            item.put("machineCode", m.getMacCode());
            item.put("machineName", m.getMacName());
            item.put("cncType", m.getCncType());
            item.put("workCenterId", m.getWorkCenterId());
            item.put("workshopId", m.getWorkshopId());
            item.put("status", m.getStatus());
            item.put("taskCount", list.size());
            item.put("planMinutes", Math.round(planMin));
            item.put("doneMinutes", Math.round(doneMin));
            item.put("capacityMinutes", Math.round(dailyCapacity * days));
            double load = planMin / (dailyCapacity * days) * 100;
            item.put("loadRate", Math.round(load * 10) / 10.0);
            item.put("level", load > 95 ? "OVER" : load > 75 ? "HIGH" : load > 40 ? "NORMAL" : "LOW");
            result.add(item);
        }
        return result;
    }

    /** 甘特图数据：按机床分组的工序任务条。 */
    public List<Map<String, Object>> gantt(LocalDateTime from, LocalDateTime to) {
        List<ProdOrderStep> steps = stepMapper.selectList(new QueryWrapper<ProdOrderStep>()
                .ge("plan_start", from).le("plan_start", to).orderByAsc("plan_start"));
        Map<Long, ProdOrder> orders = orderMapper.selectList(null).stream()
                .collect(Collectors.toMap(ProdOrder::getId, o -> o));
        List<Map<String, Object>> list = new ArrayList<>();
        for (ProdOrderStep s : steps) {
            ProdOrder o = orders.get(s.getOrderId());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.getId());
            m.put("orderId", s.getOrderId());
            m.put("orderNo", s.getOrderNo());
            m.put("productName", o == null ? null : o.getProductName());
            m.put("priority", o == null ? null : o.getPriority());
            m.put("priorityScore", o == null ? null : o.getPriorityScore());
            m.put("seqNo", s.getSeqNo());
            m.put("procName", s.getProcName());
            m.put("machineId", s.getMachineId());
            m.put("machineCode", s.getMachineCode());
            m.put("wcName", s.getWcName());
            m.put("planStart", s.getPlanStart());
            m.put("planEnd", s.getPlanEnd());
            m.put("planQty", s.getPlanQty());
            m.put("finishedQty", s.getFinishedQty());
            m.put("status", s.getStatus());
            m.put("ncProgramNo", s.getNcProgramNo());
            double plan = nz(s.getPlanQty());
            m.put("progress", plan <= 0 ? 0 : Math.min(100, Math.round(nz(s.getFinishedQty()) / plan * 100)));
            list.add(m);
        }
        return list;
    }

    // ==================================================================
    //  3. 派工
    // ==================================================================

    @Transactional
    public ProdDispatch createDispatch(Long stepId, Long machineId, Long employeeId, Long shiftId, BigDecimal planQty) {
        ProdOrderStep probe = stepMapper.selectById(stepId);
        if (probe == null) throw new BizException("工序任务不存在");
        // 全局锁顺序：工单 → 工序/派工单 → 机台。先锁工单再锁工序行，
        // 避免与「取消工单（先锁工单再更新工序）」并发时形成锁环
        ProdOrder order = lockOrder(probe.getOrderId());
        ProdOrderStep step = stepMapper.selectOne(new QueryWrapper<ProdOrderStep>()
                .eq("id", stepId).last("FOR UPDATE"));
        if (step == null) throw new BizException("工序任务不存在");
        // DISPATCHED 可能来自排产（自动排产 / 手动指派，只分配了机台与时间、还没有派工单），
        // 是否已派工以下面的「未关闭派工单」检查为准，而不是只看工序状态
        if (!"PENDING".equals(step.getStatus()) && !"DISPATCHED".equals(step.getStatus())) {
            throw new BizException(BizException.CONFLICT, "工序「" + step.getProcName() + "」当前状态为「"
                    + step.getStatus() + "」，只有待派工或已排产的工序才能派工");
        }
        Long open = dispatchMapper.selectCount(new QueryWrapper<ProdDispatch>()
                .eq("step_id", stepId).in("status", List.of("DISPATCHED", "RECEIVED", "RUNNING")));
        if (open != null && open > 0) {
            throw new BizException(BizException.CONFLICT, "工序「" + step.getProcName() + "」已有未关闭的派工单，请勿重复派工");
        }
        if ("FINISHED".equals(order.getStatus()) || "CANCELED".equals(order.getStatus())
                || "HOLD".equals(order.getStatus())) {
            throw new BizException(BizException.CONFLICT, "工单 " + order.getOrderNo() + " 已是「"
                    + order.getStatus() + "」状态，不能派工");
        }

        if (machineId != null) {
            MdMachine m = machineMapper.selectById(machineId);
            if (m == null) throw new BizException("机床不存在");
            step.setMachineId(m.getId());
            step.setMachineCode(m.getMacCode());
        }
        MdEmployee emp = employeeId == null ? null : employeeMapper.selectById(employeeId);
        MdShift shift = shiftId == null ? null : shiftMapper.selectById(shiftId);

        ProdDispatch d = new ProdDispatch();
        d.setDispatchNo(CodeGen.next("DP"));
        d.setOrderId(order.getId());
        d.setOrderNo(order.getOrderNo());
        d.setStepId(step.getId());
        d.setSeqNo(step.getSeqNo());
        d.setProcName(step.getProcName());
        d.setMachineId(step.getMachineId());
        d.setMachineCode(step.getMachineCode());
        d.setEmployeeId(emp == null ? null : emp.getId());
        d.setEmployeeName(emp == null ? null : emp.getEmpName());
        d.setTeamName(emp == null ? null : emp.getTeamName());
        d.setShiftId(shift == null ? null : shift.getId());
        d.setShiftName(shift == null ? null : shift.getShiftName());
        d.setPlanQty(planQty == null ? step.getPlanQty() : planQty);
        d.setPlanStart(step.getPlanStart());
        d.setPlanEnd(step.getPlanEnd());
        d.setDispatchTime(LocalDateTime.now());
        d.setStatus("DISPATCHED");
        d.setNcProgramNo(step.getNcProgramNo());
        dispatchMapper.insert(d);

        step.setStatus("DISPATCHED");
        stepMapper.updateById(step);
        if (!"IN_PROGRESS".equals(order.getStatus()) && !"FINISHED".equals(order.getStatus())) {
            order.setStatus("IN_PROGRESS");
            orderMapper.updateById(order);
        }
        return d;
    }

    @Transactional
    public void receiveDispatch(Long dispatchId) {
        ProdDispatch probe = dispatchMapper.selectById(dispatchId);
        if (probe == null) throw new BizException(BizException.NOT_FOUND, "派工单不存在：" + dispatchId);
        lockOrder(probe.getOrderId());
        ProdDispatch d = lockDispatch(dispatchId);
        if ("FINISHED".equals(d.getStatus()) || "CANCELED".equals(d.getStatus())) {
            throw new BizException(BizException.CONFLICT, "派工单 " + d.getDispatchNo() + " 已是「"
                    + d.getStatus() + "」状态，不能再接单");
        }
        if ("RUNNING".equals(d.getStatus())) {
            throw new BizException(BizException.CONFLICT, "派工单 " + d.getDispatchNo() + " 已开工，不能退回待接单");
        }
        if ("RECEIVED".equals(d.getStatus())) return;
        if (!"DISPATCHED".equals(d.getStatus())) {
            throw new BizException(BizException.CONFLICT, "派工单 " + d.getDispatchNo() + " 当前状态为「"
                    + d.getStatus() + "」，不能接单");
        }
        d.setStatus("RECEIVED");
        d.setReceiveTime(LocalDateTime.now());
        dispatchMapper.updateById(d);
    }

    // ==================================================================
    //  4. 车间报工
    // ==================================================================

    /**
     * 开工：派工单状态置 RUNNING，工序任务置 RUNNING，并记录机床状态跃迁。
     *
     * <p>开工前先做状态机校验 —— 已完工/已取消的派工单、已完工的工序任务都不允许再开工，
     * 否则（这是修复前真实发生过的）对一张 FINISHED 的派工单再点一次「开工」，
     * 工序任务会从 FINISHED 退回 RUNNING，后续报工继续累加数量，
     * 而订单仍是「已完成」，同一张工单出现两套互相矛盾的状态。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> startWork(Long dispatchId, String ncProgramNo) {
        ProdDispatch probe = dispatchMapper.selectById(dispatchId);
        if (probe == null) throw new BizException(BizException.NOT_FOUND, "派工单不存在：" + dispatchId);
        // 全局锁顺序：工单 → 派工单 → 机台。必须先锁工单再锁派工单，
        // 否则与「取消工单（先锁工单再更新派工单）」并发时会形成锁环死锁
        ProdOrder order = lockOrder(probe.getOrderId());
        ProdDispatch d = lockDispatch(dispatchId);
        // 先锁机台行再做「同机是否已有 RUNNING 派工单」检查，把并发开工串行化；
        // 只在应用内做 count 再 update 会让两张并发请求同时通过检查（实测 6 张同机派工全部开工成功）
        lockMachine(d.getMachineId());
        ProdOrderStep step = stepMapper.selectById(d.getStepId());
        if (step == null) throw new BizException("工序任务不存在");
        requireReportable(d, step, order);
        if ("RUNNING".equals(d.getStatus())) {
            throw new BizException(BizException.CONFLICT, "派工单 " + d.getDispatchNo() + " 已开工，请勿重复开工");
        }
        if ("INSPECTING".equals(step.getStatus())) {
            throw new BizException(BizException.CONFLICT, "工序「" + step.getProcName() + "」正在检验中，不能重复开工");
        }
        if (ncProgramNo != null && !ncProgramNo.isBlank()
                && step.getNcProgramNo() != null && !step.getNcProgramNo().equals(ncProgramNo)) {
            throw new BizException("程序号校验不通过：工艺要求 " + step.getNcProgramNo()
                    + "，机床实际执行 " + ncProgramNo + "。请确认后再开工。");
        }
        assertMachineFree(d.getMachineId(), d.getId(), d.getMachineCode());
        LocalDateTime now = LocalDateTime.now();

        d.setStatus("RUNNING");
        if (d.getReceiveTime() == null) d.setReceiveTime(now);
        dispatchMapper.updateById(d);

        step.setStatus("RUNNING");
        if (step.getActualStart() == null) step.setActualStart(now);
        if (ncProgramNo != null && !ncProgramNo.isBlank()) {
            step.setNcProgramNo(ncProgramNo);
        }
        stepMapper.updateById(step);

        ProdTaskReport r = new ProdTaskReport();
        r.setReportNo(CodeGen.next("RP"));
        r.setDispatchId(d.getId());
        r.setOrderId(d.getOrderId());
        r.setOrderNo(d.getOrderNo());
        r.setStepId(step.getId());
        r.setMachineId(d.getMachineId());
        r.setMachineCode(d.getMachineCode());
        r.setEmployeeId(d.getEmployeeId());
        r.setEmployeeName(d.getEmployeeName());
        r.setShiftId(d.getShiftId());
        r.setShiftName(d.getShiftName());
        r.setReportType("开工");
        r.setWorkDate(now.toLocalDate());
        r.setStartTime(now);
        r.setRunMinutes(BigDecimal.ZERO);
        r.setStopMinutes(BigDecimal.ZERO);
        r.setQty(BigDecimal.ZERO);
        r.setQualifiedQty(BigDecimal.ZERO);
        r.setDefectQty(BigDecimal.ZERO);
        r.setNcProgramNo(step.getNcProgramNo());
        r.setReportTime(now);
        reportMapper.insert(r);

        writeStatusLog(d.getMachineId(), d.getMachineCode(), "RUN", "开工：" + d.getOrderNo() + " " + d.getProcName(),
                d.getOrderNo(), step.getNcProgramNo());
        return Map.of("dispatchNo", d.getDispatchNo(), "reportNo", r.getReportNo(), "startTime", now.toString());
    }

    /**
     * 报工 / 完工：写入报工记录，并逐级联动工序任务与订单数量。
     *
     * @param finish true 表示完工（工序任务置 FINISHED，若全部工序完工则订单置 FINISHED）
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> reportWork(ReportRequest req, boolean finish) {
        ProdDispatch probe = dispatchMapper.selectById(req.dispatchId());
        if (probe == null) throw new BizException(BizException.NOT_FOUND, "派工单不存在：" + req.dispatchId());
        // 跨机台同时完工同一工单的不同工序时，必须锁工单行串行化汇总：
        // 否则两个事务各自读到对方尚未提交的工序状态，都会认为还有工序没完成，工单永远停在 IN_PROGRESS。
        // 同时遵守全局锁顺序 工单 → 派工单 → 机台，避免与取消工单互相等待
        ProdOrder order = lockOrder(probe.getOrderId());
        ProdDispatch d = lockDispatch(req.dispatchId());
        lockMachine(d.getMachineId());
        ProdOrderStep step = stepMapper.selectById(d.getStepId());
        if (step == null) throw new BizException(BizException.NOT_FOUND, "工序任务不存在");
        requireReportable(d, step, order);
        LocalDateTime now = LocalDateTime.now();
        /*
         * 报工也会把工序推进到 RUNNING（见下方 step.setStatus("RUNNING")），
         * 因此必须和开工走同一套「一台机同一时刻只有一张 RUNNING 派工单」约束，
         * 否则可以先在另一张派工单上开工，再对这台机上的其它派工单报工绕过互斥。
         */
        boolean alreadyRunning = "RUNNING".equals(d.getStatus());
        if (!alreadyRunning) {
            assertMachineFree(d.getMachineId(), d.getId(), d.getMachineCode());
            d.setStatus("RUNNING");
            if (d.getReceiveTime() == null) d.setReceiveTime(now);
            dispatchMapper.updateById(d);
            if (step.getActualStart() == null) step.setActualStart(now);
        }

        BigDecimal qty = nzBd(req.qty());
        BigDecimal defect = nzBd(req.defectQty());
        if (qty.doubleValue() <= 0) throw new BizException("报工数量必须大于 0");
        if (defect.doubleValue() > qty.doubleValue()) throw new BizException("不良数量不能大于报工数量");
        BigDecimal qualified = qty.subtract(defect);

        /*
         * 未填「本次加工时长」时，默认从「上次报工时刻（没有则按开工时刻）」算到此刻。
         * 不能每次都从 actualStart 起算：多次报工会把同一段时间重复累计（8:00 开工，
         * 9:00 / 10:00 各报一次会得到 60 + 120 = 180 分钟，而实际只干了 2 小时）。
         */
        LocalDateTime runFrom;
        if (step.getActualStart() != null) {
            runFrom = step.getActualStart();
            ProdTaskReport lastReport = reportMapper.selectOne(new QueryWrapper<ProdTaskReport>()
                    .eq("step_id", step.getId()).ne("report_type", "开工")
                    .orderByDesc("report_time").last("limit 1"));
            if (lastReport != null && lastReport.getReportTime() != null
                    && lastReport.getReportTime().isAfter(runFrom)) {
                runFrom = lastReport.getReportTime();
            }
        } else {
            runFrom = now.minusMinutes(30);
        }
        double runMinutes = req.runMinutes() == null
                ? Math.max(1, Duration.between(runFrom, now).toMinutes())
                : req.runMinutes();

        ProdTaskReport r = new ProdTaskReport();
        r.setReportNo(CodeGen.next("RP"));
        r.setDispatchId(d.getId());
        r.setOrderId(d.getOrderId());
        r.setOrderNo(d.getOrderNo());
        r.setStepId(step.getId());
        r.setMachineId(d.getMachineId());
        r.setMachineCode(d.getMachineCode());
        r.setEmployeeId(req.employeeId() == null ? d.getEmployeeId() : req.employeeId());
        r.setEmployeeName(req.employeeName() == null ? d.getEmployeeName() : req.employeeName());
        r.setShiftId(d.getShiftId());
        r.setShiftName(req.shiftName() == null ? d.getShiftName() : req.shiftName());
        r.setReportType(finish ? "完工" : "报工");
        r.setWorkDate(now.toLocalDate());
        r.setStartTime(req.startTime() == null ? runFrom : req.startTime());
        r.setEndTime(now);
        r.setRunMinutes(BigDecimal.valueOf(runMinutes).setScale(2, RoundingMode.HALF_UP));
        r.setStopMinutes(BigDecimal.valueOf(req.stopMinutes() == null ? 0 : req.stopMinutes()).setScale(2, RoundingMode.HALF_UP));
        r.setQty(qty);
        r.setQualifiedQty(qualified);
        r.setDefectQty(defect);
        r.setScrapReason(req.scrapReason());
        r.setNcProgramNo(req.ncProgramNo() == null ? step.getNcProgramNo() : req.ncProgramNo());
        r.setToolCode(req.toolCode());
        r.setToolOffsetNo(req.toolOffsetNo());
        r.setReportTime(now);
        r.setRemark(req.remark());
        reportMapper.insert(r);

        // ---- 工序任务联动 ----
        /*
         * 统计口径：以「已落库的报工记录」为准，不要再加上本次的 qty。
         *
         * 上面 reportMapper.insert(r) 已经把本次记录写进库了，而 sumByStep 统计的是 step_id 下的全部
         * 「报工/完工」记录 —— 所以再 + qty 就是把本次报工算了两遍（报 10 件 → 工序累计 20 件）。
         * 这里改成纯函数式的「以库为准」，避免再出现同类重复累加。
         */
        double totalFin = sumByStep(step.getId(), "qty");
        double totalDef = sumByStep(step.getId(), "defect_qty");
        step.setFinishedQty(bd(totalFin));
        step.setDefectQty(bd(totalDef));
        step.setQualifiedQty(bd(Math.max(0, totalFin - totalDef)));
        step.setRunMinutes(bd(nz(step.getRunMinutes()) + runMinutes));
        step.setStopMinutes(bd(nz(step.getStopMinutes()) + (req.stopMinutes() == null ? 0 : req.stopMinutes())));
        if (req.ncProgramNo() != null && !req.ncProgramNo().isBlank()) step.setNcProgramNo(req.ncProgramNo());
        boolean stepCompleted = finish || totalFin >= nz(step.getPlanQty());
        if (stepCompleted) {
            step.setStatus(nz(step.getIsInspection()) == 1 ? "INSPECTING" : "FINISHED");
            step.setActualEnd(now);
        } else {
            step.setStatus("RUNNING");
        }
        stepMapper.updateById(step);

        // ---- 订单联动 ----
        /*
         * 订单完工数量 = 最后一道工序（seqNo 最大）的完工数 —— 只有走完工艺路线最后一道工序才是成品。
         * 早先这里取的是各工序的最大值，等于用「最领先的那道工序产量」冒充成品数，
         * 多工序订单的完成率会系统性偏高（例：第 1 道做了 62 件、第 2 道才 30 件，却报 62 件成品）。
         * 工序进度另有 stepDone/stepCount 指标表达，不靠这个字段。
         */
        List<ProdOrderStep> all = stepMapper.selectList(new QueryWrapper<ProdOrderStep>()
                .eq("order_id", order.getId()).orderByDesc("seq_no"));
        syncOrderRollup(order, all);

        // ---- 派工单联动 ----
        /*
         * 工序任务一旦完成（报满计划量或显式完工），派工单必须同步关闭。
         * 早先只有显式「完工」才关闭派工单，于是「报满计划量」的工序会留下一个
         * RUNNING 的派工单，操作工再点一次报工就继续加数量 —— 这正是重复报工的入口。
         */
        if (stepCompleted) {
            d.setStatus("FINISHED");
            dispatchMapper.updateById(d);
            writeStatusLog(d.getMachineId(), d.getMachineCode(), "IDLE",
                    "完工：" + d.getOrderNo() + " " + d.getProcName(), d.getOrderNo(), step.getNcProgramNo());
            // 检验工序报满后工序停在 INSPECTING，必须有一张关联该工序的终检单，
            // 质检判定合格才能放行工序并联动工单完工；否则检验工序永远没有入口可判
            if (nz(step.getIsInspection()) == 1) {
                createFinalInspection(order, step, d, now);
            }
        }

        // ---- 追溯记录联动 ----
        appendTraceLog(order, step, d, qty, runMinutes, all, req.toolCode(), req.toolOffsetNo());

        return Map.of("reportNo", r.getReportNo(), "stepStatus", step.getStatus(),
                "orderStatus", order.getStatus(), "finishedQty", step.getFinishedQty());
    }

    /** 按工单最后一道工序重算订单完工数量与状态（报工与检验放行共用）。 */
    private void syncOrderRollup(ProdOrder order, List<ProdOrderStep> all) {
        ProdOrderStep lastStep = all.isEmpty() ? null : all.get(0);
        double orderFin = lastStep == null ? 0 : nz(lastStep.getFinishedQty());
        double orderDef = lastStep == null ? 0 : nz(lastStep.getDefectQty());
        order.setFinishedQty(bd(orderFin));
        order.setDefectQty(bd(orderDef));
        order.setQualifiedQty(bd(Math.max(0, orderFin - orderDef)));
        boolean allDone = all.stream().allMatch(s -> "FINISHED".equals(s.getStatus()));
        if (allDone && orderFin >= nz(order.getPlanQty())) {
            order.setStatus("FINISHED");
        } else if (!"FINISHED".equals(order.getStatus()) && !"HOLD".equals(order.getStatus())) {
            order.setStatus("IN_PROGRESS");
        }
        orderMapper.updateById(order);
    }

    /**
     * 检验合格后放行已完工的检验工序：工序置 FINISHED 并联动订单完工。
     *
     * <p>检验工序报满计划量时状态是 INSPECTING，此前没有任何路径把它推进到 FINISHED，
     * 导致带终检的工单永远无法完工。数量未报满的（首件放行）：放弃，由调用方改回 RUNNING。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void finishStepAfterInspection(Long stepId) {
        ProdOrderStep probe = stepMapper.selectById(stepId);
        if (probe == null) return;
        ProdOrder order = lockOrder(probe.getOrderId());
        ProdOrderStep step = stepMapper.selectOne(new QueryWrapper<ProdOrderStep>()
                .eq("id", stepId).last("FOR UPDATE"));
        if (step == null || !"INSPECTING".equals(step.getStatus())) return;
        if (nz(step.getFinishedQty()) < nz(step.getPlanQty())) return;
        step.setStatus("FINISHED");
        if (step.getActualEnd() == null) step.setActualEnd(LocalDateTime.now());
        stepMapper.updateById(step);
        List<ProdOrderStep> all = stepMapper.selectList(new QueryWrapper<ProdOrderStep>()
                .eq("order_id", order.getId()).orderByDesc("seq_no"));
        syncOrderRollup(order, all);
    }

    /**
     * 检验合格但未报满（例如操作工提前点了完工）：工序回到 RUNNING，并重开最近一张已关闭的派工单。
     *
     * <p>派工单若不重开仍是 FINISHED，终端看不到任务、补报直接 409；重开后派工单为 RECEIVED，
     * 再次开工或报工时仍会经过同机互斥校验，不会与机台上其它加工任务冲突。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void reopenStepAfterInspection(Long stepId) {
        ProdOrderStep probe = stepMapper.selectById(stepId);
        if (probe == null) return;
        lockOrder(probe.getOrderId());
        ProdOrderStep step = stepMapper.selectOne(new QueryWrapper<ProdOrderStep>()
                .eq("id", stepId).last("FOR UPDATE"));
        if (step == null || !"INSPECTING".equals(step.getStatus())) return;
        stepMapper.update(null, new UpdateWrapper<ProdOrderStep>()
                .eq("id", stepId)
                .set("status", "RUNNING")
                .set("actual_end", null));
        ProdDispatch d = dispatchMapper.selectOne(new QueryWrapper<ProdDispatch>()
                .eq("step_id", stepId).eq("status", "FINISHED").orderByDesc("id").last("limit 1"));
        if (d != null) {
            d.setStatus("RECEIVED");
            dispatchMapper.updateById(d);
        }
    }

    /**
     * 写序列号级追溯记录。
     *
     * <p>口径：序列号 = 一件产品。一次报工 N 件，就为「本工序还没有记录过的」前 N 个序列号各写一条
     * 记录，每条只记 1 件。修复前的实现有三个问题：
     * <ol>
     *   <li>写死 {@code limit 5}：一张工单的第 6 个序列号起，追溯链直接断掉；</li>
     *   <li>每次报工都给同一批序列号再写一遍：正向追溯的时间线上全是重复工序行；</li>
     *   <li>每条记录都写整批 qty：报 10 件就给每个序列号记 10 件，数量无从解释。</li>
     * </ol>
     * 另外补齐毛坯批次（取序列号自己的批次号）—— 不写这一列，「按炉号反查受影响序列号」
     * 这条反向追溯链路在真实报工数据上永远是空的（只有演示数据生成器会写它）。
     *
     * @param allSteps 该工单的全部工序任务（用于判断是否走到了最后一道工序）
     */
    private void appendTraceLog(ProdOrder order, ProdOrderStep step, ProdDispatch d, BigDecimal qty,
                                double runMinutes, List<ProdOrderStep> allSteps,
                                String reportedToolCode, String reportedToolOffsetNo) {
        int pieces = (int) Math.floor(nz(qty));
        if (pieces <= 0) return;

        List<TraceSn> sns = snMapper.selectList(new QueryWrapper<TraceSn>()
                .eq("order_id", order.getId()).ne("status", "报废").orderByAsc("id"));
        if (sns.isEmpty()) return;

        int seqNo = step.getSeqNo() == null ? 0 : step.getSeqNo();
        // 本工序已经记录过的序列号：避免同一工序被反复写入（这是「时间线重复行」的根因）
        Set<String> covered = traceLogMapper.selectList(new QueryWrapper<TraceLog>()
                        .eq("step_id", step.getId()).isNotNull("sn_code").select("sn_code"))
                .stream().map(TraceLog::getSnCode).collect(Collectors.toSet());

        /*
         * 不再用 currentStep <= seqNo 过滤：工序乱序报工（后道先报）时，
         * currentStep 会被推高，之后补报前道工序会被该条件过滤掉，追溯链永久缺一环。
         * 「本工序是否已记录过」由 covered 集合保证，currentStep 只向前推进。
         */
        List<TraceSn> targets = sns.stream()
                .filter(s -> !covered.contains(s.getSnCode()))
                .limit(pieces)
                .toList();
        if (targets.isEmpty()) return;

        ToolLedger tool = d.getMachineId() == null ? null
                : toolMapper.selectOne(new QueryWrapper<ToolLedger>().eq("machine_id", d.getMachineId()).last("limit 1"));
        // 优先记录本次报工实际使用的刀具/刀补，未填时才回退到机台当前刀
        String toolCode = (reportedToolCode != null && !reportedToolCode.isBlank())
                ? reportedToolCode : (tool == null ? null : tool.getToolCode());
        String toolOffsetNo = (reportedToolOffsetNo != null && !reportedToolOffsetNo.isBlank())
                ? reportedToolOffsetNo : (tool == null ? null : tool.getOffsetNo());
        boolean lastStep = allSteps.stream().allMatch(s -> s.getSeqNo() == null || s.getSeqNo() <= seqNo);
        LocalDateTime now = LocalDateTime.now();
        double minutesPerPiece = runMinutes / targets.size();

        for (TraceSn sn : targets) {
            TraceLog tl = new TraceLog();
            tl.setSnCode(sn.getSnCode());
            tl.setOrderId(order.getId());
            tl.setOrderNo(order.getOrderNo());
            tl.setStepId(step.getId());
            tl.setSeqNo(step.getSeqNo());
            tl.setProcName(step.getProcName());
            tl.setMachineId(d.getMachineId());
            tl.setMachineCode(d.getMachineCode());
            tl.setEmployeeId(d.getEmployeeId());
            tl.setOperator(d.getEmployeeName());
            tl.setNcProgramNo(step.getNcProgramNo());
            tl.setToolCode(toolCode);
            tl.setToolOffsetNo(toolOffsetNo);
            // 毛坯批次取自「这个序列号自己」的投料批次，按批次反查才是准的
            tl.setMaterialBatch(sn.getBatchNo());
            tl.setStartTime(now.minusMinutes((long) runMinutes));
            tl.setEndTime(now);
            tl.setQty(BigDecimal.ONE);
            tl.setRunMinutes(bd(minutesPerPiece));
            tl.setQcResult("待检");
            tl.setShiftName(d.getShiftName());
            tl.setParamJson("{\"来源\":\"车间报工\",\"程序版本\":\"" + step.getNcProgramVer() + "\"}");
            traceLogMapper.insert(tl);

            if (sn.getCurrentStep() == null || seqNo > sn.getCurrentStep()) {
                sn.setCurrentStep(seqNo);
                sn.setCurrentProc(step.getProcName());
                sn.setMachineCode(d.getMachineCode());
            }
            if (lastStep && !"完工".equals(sn.getStatus())) {
                sn.setStatus("完工");
                sn.setCompleteTime(now);
            }
            snMapper.updateById(sn);
        }
    }

    /**
     * 记录机床状态跃迁：关掉上一条未结束的记录、写新记录，并把 md_machine 的当前状态同步过去。
     *
     * <p>公开给车间终端复用（{@code /terminal/machineState}）：原来终端是自己写状态日志的，
     * 忘了同步 {@code md_machine.run_state}，于是「主数据里显示运行中、日志里显示保养中」。
     */
    public void writeStatusLog(Long machineId, String machineCode, String status, String reason, String orderNo, String program) {
        if (machineId == null) return;
        ProdMachineStatusLog last = statusLogMapper.selectOne(new QueryWrapper<ProdMachineStatusLog>()
                .eq("machine_id", machineId).isNull("end_time").orderByDesc("start_time").last("limit 1"));
        LocalDateTime now = LocalDateTime.now();
        if (last != null) {
            last.setEndTime(now);
            last.setDurationSec(Duration.between(last.getStartTime(), now).getSeconds());
            statusLogMapper.updateById(last);
        }
        ProdMachineStatusLog log = new ProdMachineStatusLog();
        log.setMachineId(machineId);
        log.setMachineCode(machineCode);
        log.setStatus(status);
        log.setPrevStatus(last == null ? null : last.getStatus());
        log.setReason(reason);
        log.setOrderNo(orderNo);
        log.setNcProgramNo(program);
        log.setStartTime(now);
        log.setOperator("系统");
        statusLogMapper.insert(log);

        MdMachine m = machineMapper.selectById(machineId);
        if (m != null) {
            m.setRunState(status);
            m.setStatus(switch (status) {
                case "RUN" -> "RUN";
                case "IDLE" -> "IDLE";
                case "STOP" -> "STOP";
                case "ALARM" -> "ALARM";
                case "MAINT" -> "MAINT";
                case "OFFLINE" -> "OFFLINE";
                default -> m.getStatus();
            });
            machineMapper.updateById(m);
        }
        // 同步看板内存态：否则终端/报工写入的状态会在模拟器下一次跃迁时被旧状态覆盖
        LiveState live = machineStateRegistry.get(machineId);
        if (live != null) {
            live.setStatus(status);
            live.setStatusSince(now);
            live.setStatusReason(reason);
            if ("ALARM".equals(status)) live.setAlarmCode(reason);
        }
    }

    // ==================================================================
    //  5. 齐套检查
    // ==================================================================

    /** 按 BOM 折算毛坯/标准件需求量，与当前库存对比。CNC 车间停工的头号原因就是毛坯不齐套。 */
    public Map<String, Object> kitCheck(Long orderId) {
        ProdOrder order = requireOrder(orderId);
        List<Map<String, Object>> items = new ArrayList<>();
        boolean ready = true;

        // 多版本 BOM 并存时：明确启用的最新版本优先，空状态视为历史兼容数据，
        // 只有在没有任何启用版本时才回退使用，不能被更新的空状态版本压过启用版本
        List<MdBom> boms = bomMapper.selectList(new QueryWrapper<MdBom>()
                .eq("product_mat_id", order.getProductMatId())
                .and(w -> w.eq("status", 1).or().isNull("status"))
                .orderByDesc("id"));
        MdBom bom = boms.stream().filter(b -> Integer.valueOf(1).equals(b.getStatus())).findFirst()
                .orElse(boms.isEmpty() ? null : boms.get(0));
        if (bom == null) {
            Long disabledCount = bomMapper.selectCount(new QueryWrapper<MdBom>()
                    .eq("product_mat_id", order.getProductMatId()));
            boolean hasDisabled = disabledCount != null && disabledCount > 0;
            // 用 LinkedHashMap 而不是 Map.of：Map.of 不允许 null 值，
            // 一旦工单的产品/单号有历史空值就会直接抛 NPE（500），把「没维护 BOM」变成接口报错
            Map<String, Object> noBom = new LinkedHashMap<>();
            noBom.put("orderNo", order.getOrderNo());
            noBom.put("productName", order.getProductName());
            noBom.put("hasBom", false);
            noBom.put("ready", false);
            noBom.put("items", items);
            noBom.put("message", hasDisabled ? "该产品只有停用状态的 BOM，请先启用后再做齐套检查"
                    : "该产品未维护 BOM，无法校验齐套");
            return noBom;
        }
        List<MdBomItem> bomItems = bomItemMapper.selectList(new QueryWrapper<MdBomItem>().eq("bom_id", bom.getId()));
        double qty = nz(order.getPlanQty());
        for (MdBomItem bi : bomItems) {
            MdMaterial mat = bi.getMatId() == null ? null : materialMapper.selectById(bi.getMatId());
            double need = nz(bi.getQtyPer()) * qty * (1 + nz(bi.getScrapRate()) / 100.0);
            double stock = mat == null ? 0 : nz(mat.getCurrentStock());
            boolean enough = stock >= need;
            if (!enough) ready = false;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("matCode", bi.getMatCode());
            m.put("matName", bi.getMatName());
            m.put("matType", bi.getItemType());
            m.put("qtyPer", bi.getQtyPer());
            m.put("scrapRate", bi.getScrapRate());
            m.put("needQty", Math.round(need * 100) / 100.0);
            m.put("stockQty", stock);
            m.put("unit", mat == null ? null : mat.getUnit());
            m.put("gapQty", enough ? 0 : Math.round((need - stock) * 100) / 100.0);
            m.put("enough", enough);
            items.add(m);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("orderNo", order.getOrderNo());
        result.put("productName", order.getProductName());
        result.put("planQty", order.getPlanQty());
        result.put("hasBom", true);
        result.put("ready", ready);
        result.put("items", items);
        result.put("message", ready ? "物料齐套，可安排生产" : "物料不齐套，请先补料或调整计划");
        return result;
    }

    // ==================================================================
    //  工具
    // ==================================================================

    /** 锁定派工单行（事务内 FOR UPDATE），用于串行化同一派工单的并发操作。 */
    private ProdDispatch lockDispatch(Long dispatchId) {
        ProdDispatch d = dispatchMapper.selectOne(new QueryWrapper<ProdDispatch>()
                .eq("id", dispatchId).last("FOR UPDATE"));
        if (d == null) throw new BizException(BizException.NOT_FOUND, "派工单不存在：" + dispatchId);
        return d;
    }

    /** 锁定机台行（事务内 FOR UPDATE），把同一台机的开工/报工请求串行化。 */
    private void lockMachine(Long machineId) {
        if (machineId == null) return;
        machineMapper.selectOne(new QueryWrapper<MdMachine>().eq("id", machineId).last("FOR UPDATE"));
    }

    /** 锁定工单行（事务内 FOR UPDATE），把同一工单跨机台的报工/检验放行串行化。 */
    private ProdOrder lockOrder(Long orderId) {
        ProdOrder o = orderMapper.selectOne(new QueryWrapper<ProdOrder>()
                .eq("id", orderId).last("FOR UPDATE"));
        if (o == null) throw new BizException(BizException.NOT_FOUND, "生产订单不存在：" + orderId);
        return o;
    }

    /** 供检验判定在检查/放行终检单前锁定工单行，使同一工单的检验判定串行化。 */
    public void lockOrderForInspection(Long orderId) {
        if (orderId != null) lockOrder(orderId);
    }

    /** 校验机台当前没有其它 RUNNING 派工单；调用前必须已持有 {@link #lockMachine} 行锁。 */
    private void assertMachineFree(Long machineId, Long excludeDispatchId, String machineCode) {
        if (machineId == null) return;
        Long running = dispatchMapper.selectCount(new QueryWrapper<ProdDispatch>()
                .eq("machine_id", machineId).eq("status", "RUNNING")
                .ne(excludeDispatchId != null, "id", excludeDispatchId));
        if (running != null && running > 0) {
            throw new BizException(BizException.CONFLICT, "机台 " + machineCode
                    + " 已有正在加工的派工单，请先完工后再开工");
        }
    }

    /** 检验工序报满后自动生成终检单（含默认检验项，均为待检）。 */
    private void createFinalInspection(ProdOrder order, ProdOrderStep step, ProdDispatch d, LocalDateTime now) {
        QcInspection ins = new QcInspection();
        ins.setInspNo(CodeGen.next("QC"));
        ins.setInspType("FINAL");
        ins.setOrderId(order.getId());
        ins.setOrderNo(order.getOrderNo());
        ins.setStepId(step.getId());
        ins.setProcName(step.getProcName());
        ins.setMachineId(d.getMachineId());
        ins.setMachineCode(d.getMachineCode());
        ins.setProductName(order.getProductName());
        ins.setSampleQty(1);
        ins.setQualifiedQty(0);
        ins.setDefectQty(0);
        ins.setResult("PENDING");
        String inspector = UserContext.realName();
        ins.setInspector(inspector == null ? "待检" : inspector);
        ins.setInspTime(now);
        ins.setConclusion("终检检验进行中");
        qcInspectionMapper.insert(ins);
        QcInspectionTemplates.insertDefaultItems(qcInspectionItemMapper, ins.getId());
    }

    /**
     * 报工/开工前的前置校验：状态机不允许的操作一律拒绝。
     *
     * <p>这是「已完工的工序还能继续报工」这类数据事故的唯一防线 —— 校验放在 Service 层，
     * 无论请求来自车间终端、计划员页面还是直接调接口都绕不过去。
     */
    private void requireReportable(ProdDispatch d, ProdOrderStep step, ProdOrder order) {
        if (d == null || step == null) throw new BizException(BizException.NOT_FOUND, "派工单或工序任务不存在");
        if ("FINISHED".equals(d.getStatus()) || "CANCELED".equals(d.getStatus())) {
            throw new BizException(BizException.CONFLICT, "派工单 " + d.getDispatchNo() + " 已是「"
                    + d.getStatus() + "」状态，不能重复开工或报工");
        }
        if ("FINISHED".equals(step.getStatus())) {
            throw new BizException(BizException.CONFLICT, "工序「" + step.getProcName()
                    + "」已完工（累计 " + nz(step.getFinishedQty()) + " 件），如需补报请先由计划员重新下达该工序");
        }
        if ("CANCELED".equals(step.getStatus())) {
            throw new BizException(BizException.CONFLICT, "工序「" + step.getProcName() + "」已取消");
        }
        if ("INSPECTING".equals(step.getStatus())) {
            throw new BizException(BizException.CONFLICT, "工序「" + step.getProcName() + "」已报满并进入检验，请先完成检验放行");
        }
        if ("FINISHED".equals(order.getStatus()) || "CANCELED".equals(order.getStatus())) {
            throw new BizException(BizException.CONFLICT, "工单 " + order.getOrderNo() + " 已是「"
                    + order.getStatus() + "」状态，不能继续报工");
        }
        if ("HOLD".equals(order.getStatus())) {
            throw new BizException(BizException.CONFLICT, "工单 " + order.getOrderNo() + " 已挂起，请先恢复生产后再报工");
        }
    }

    private ProdOrder requireOrder(Long id) {
        ProdOrder o = orderMapper.selectById(id);
        if (o == null) throw new BizException(BizException.NOT_FOUND, "生产订单不存在：" + id);
        return o;
    }

    private ProdDispatch requireDispatch(Long id) {
        ProdDispatch d = dispatchMapper.selectById(id);
        if (d == null) throw new BizException(BizException.NOT_FOUND, "派工单不存在：" + id);
        return d;
    }

    private double sumByStep(Long stepId, String column) {
        return reportMapper.selectList(new QueryWrapper<ProdTaskReport>()
                        .eq("step_id", stepId)
                        .ne("report_type", "开工"))
                .stream().mapToDouble(x -> "qty".equals(column) ? nz(x.getQty()) : nz(x.getDefectQty())).sum();
    }

    private static double nz(BigDecimal v) {
        return v == null ? 0 : v.doubleValue();
    }

    private static double nz(Integer v) {
        return v == null ? 0 : v;
    }

    private static BigDecimal nzBd(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal bd(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP);
    }

    /** 报工请求。 */
    public record ReportRequest(Long dispatchId, BigDecimal qty, BigDecimal defectQty, Double runMinutes,
                                Double stopMinutes, String scrapReason, String ncProgramNo, String toolCode,
                                String toolOffsetNo, LocalDateTime startTime, Long employeeId, String employeeName,
                                String shiftName, String remark) {
    }

    /** 补全停机记录的派生字段（时长、默认状态）。 */
    public ProdStopRecord fillStop(ProdStopRecord s) {
        if (s.getStartTime() != null && s.getEndTime() != null) {
            s.setDurationMin(bd(Duration.between(s.getStartTime(), s.getEndTime()).toMinutes()));
        }
        // 没有结束时间的是「进行中」停机，默认为已关闭会导致后续 /stop/close 被当成重复关闭拒绝
        if (s.getStatus() == null) s.setStatus(s.getEndTime() == null ? "处理中" : "已关闭");
        return s;
    }

    /** 供其它服务复用的停机写库（保留统一入口，避免各处重复造轮子）。 */
    public ProdStopRecord saveStop(ProdStopRecord s) {
        fillStop(s);
        stopMapper.insert(s);
        return s;
    }

    /** 供看板复用的「今日已完工数量」。 */
    public double todayOutput(String machineCode) {
        List<ProdTaskReport> list = reportMapper.selectList(new QueryWrapper<ProdTaskReport>()
                .eq("work_date", LocalDate.now())
                .eq(machineCode != null, "machine_code", machineCode));
        return list.stream().mapToDouble(r -> nz(r.getQty())).sum();
    }
}
