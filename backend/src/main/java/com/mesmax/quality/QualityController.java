package com.mesmax.quality;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.mesmax.common.BaseCrudController;
import com.mesmax.common.BizException;
import com.mesmax.common.CodeGen;
import com.mesmax.common.R;
import com.mesmax.common.UserContext;
import com.mesmax.entity.MdMachine;
import com.mesmax.entity.ProdOrder;
import com.mesmax.entity.ProdOrderStep;
import com.mesmax.entity.QcInspection;
import com.mesmax.entity.QcInspectionItem;
import com.mesmax.mapper.MdMachineMapper;
import com.mesmax.mapper.ProdOrderMapper;
import com.mesmax.mapper.ProdOrderStepMapper;
import com.mesmax.mapper.QcInspectionItemMapper;
import com.mesmax.mapper.QcInspectionMapper;
import com.mesmax.production.ProductionService;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 质量检验：首件 / 巡检 / 终检。
 *
 * <p>CNC 多品种小批量场景下，「首件检验」是最有价值的一道防线：工艺路线上的关键工序
 * （is_key_proc=1）在批量加工前必须先出首件结论，否则一旦程序或刀补有误就是整批报废。
 */
@RestController
@RequestMapping("/qc")
public class QualityController extends BaseCrudController<QcInspection> {

    private final QcInspectionMapper mapper;
    private final QcInspectionItemMapper itemMapper;
    private final ProdOrderStepMapper stepMapper;
    private final MdMachineMapper machineMapper;
    private final ProdOrderMapper orderMapper;
    private final ProductionService productionService;

    public QualityController(QcInspectionMapper mapper, QcInspectionItemMapper itemMapper,
                             ProdOrderStepMapper stepMapper, MdMachineMapper machineMapper,
                             ProdOrderMapper orderMapper, ProductionService productionService) {
        this.mapper = mapper;
        this.itemMapper = itemMapper;
        this.stepMapper = stepMapper;
        this.machineMapper = machineMapper;
        this.orderMapper = orderMapper;
        this.productionService = productionService;
    }

    @Override
    protected BaseMapper<QcInspection> mapper() {
        return mapper;
    }

    @Override
    protected void beforeCreate(QcInspection entity) {
        if (entity.getInspNo() == null || entity.getInspNo().isBlank()) entity.setInspNo(CodeGen.next("QC"));
        if (entity.getInspTime() == null) entity.setInspTime(LocalDateTime.now());
        if (entity.getInspector() == null) entity.setInspector(UserContext.realName());
        // 判定结论只能由 judge 根据检验项汇总生成；通用新增不允许自带 PASS/FAIL 混入终检放行判断
        if (entity.getResult() != null && !"PENDING".equals(entity.getResult())) {
            throw new BizException("检验结论只能由判定接口根据检验项生成，新建检验单不能直接写入判定结果");
        }
        entity.setResult("PENDING");
    }

    @Override
    protected void beforeUpdate(QcInspection entity) {
        // 更新仅在字段缺失时补齐，不覆盖已有值
        if (entity.getInspTime() == null) entity.setInspTime(LocalDateTime.now());
        if (entity.getId() != null) {
            // 通用 /save（带 id）与 /update 也必须与 saveItem/judge 相同锁序：
            // BaseCrudController 的保存/更新方法已开启事务，此处先锁工单再锁检验单，
            // 重新确认完工状态后才能执行 updateById，避免判定完工后又被并发改成 FAIL。
            QcInspection probe = mapper.selectById(entity.getId());
            if (probe != null) {
                QcInspection current = lockInspection(probe);
                if (current != null) {
                    requireUnlocked(current);
                    requireGenericFieldsUnchanged(entity, current);
                }
            }
        }
    }

    /**
     * 通用 /save 与 /update 只能修改描述性字段：判定结果由 judge 根据检验项生成，
     * 检验类型与所属工单/工序决定放行门禁的归属，均不允许通过通用接口改写。
     */
    private void requireGenericFieldsUnchanged(QcInspection entity, QcInspection current) {
        if (entity.getResult() != null && !entity.getResult().equals(current.getResult())) {
            throw new BizException("检验结论只能由判定接口根据检验项生成，不能通过通用保存/更新直接修改");
        }
        if (entity.getInspType() != null && !entity.getInspType().equals(current.getInspType())) {
            throw new BizException("检验类型不能通过通用保存/更新修改");
        }
        if (entity.getOrderId() != null && !entity.getOrderId().equals(current.getOrderId())) {
            throw new BizException("检验单所属工单不能通过通用保存/更新修改");
        }
        if (entity.getStepId() != null && !entity.getStepId().equals(current.getStepId())) {
            throw new BizException("检验单所属工序不能通过通用保存/更新修改");
        }
    }

    /**
     * 已完工工单/工序的检验记录已锁定：不得再改实测值、删除检验项或重新判定，
     * 否则会出现「工单已 FINISHED，终检又被改成 FAIL」这类状态矛盾。
     * 仍在 INSPECTING 的工序（包括终检失败后的复检）不受影响，可以继续录入与重新判定。
     */
    private boolean isLocked(QcInspection ins) {
        if (ins == null) return false;
        Long orderId = ins.getOrderId();
        if (ins.getStepId() != null) {
            ProdOrderStep step = stepMapper.selectById(ins.getStepId());
            if (step != null) {
                if ("FINISHED".equals(step.getStatus())) return true;
                if (orderId == null) orderId = step.getOrderId();
            }
        }
        if (orderId != null) {
            ProdOrder order = orderMapper.selectById(orderId);
            return order != null && "FINISHED".equals(order.getStatus());
        }
        return false;
    }

    private void requireUnlocked(QcInspection ins) {
        if (isLocked(ins)) {
            throw new BizException(BizException.CONFLICT,
                    "关联工单/工序已完工，检验记录已锁定，不能修改实测值或重新判定");
        }
    }

    private Long orderIdOf(QcInspection ins) {
        if (ins == null) return null;
        if (ins.getOrderId() != null) return ins.getOrderId();
        if (ins.getStepId() != null) {
            // 用 selectOne 而非 selectById，避免与 isLocked 的 selectById 命中同一 MyBatis 一级缓存
            ProdOrderStep step = stepMapper.selectOne(new QueryWrapper<ProdOrderStep>()
                    .eq("id", ins.getStepId()));
            if (step != null) return step.getOrderId();
        }
        return null;
    }

    /**
     * 统一加锁顺序：先锁所属工单行，再锁检验单行，返回加锁后重新读取的检验单。
     *
     * <p>saveItem / deleteItem / judge / delete 都要经过这里，与工单完工（工单 -> 工序）
     * 保持同一锁序，避免并发写入与完工判定交错提交，也避免锁序相反导致死锁。
     */
    private QcInspection lockInspection(QcInspection probe) {
        if (probe == null) return null;
        productionService.lockOrderForInspection(orderIdOf(probe));
        return mapper.selectOne(new QueryWrapper<QcInspection>()
                .eq("id", probe.getId()).last("FOR UPDATE"));
    }

    /**
     * 检验项新增/修改/删除后，已判定（PASS/FAIL）的检验单必须退回 PENDING：
     * 结论只能由当前检验项重新汇总，不能让旧 PASS 继续参与同工序的终检放行判断。
     */
    private void revertJudgedInspection(QcInspection ins) {
        if (ins == null) return;
        if (ins.getResult() == null || "PENDING".equals(ins.getResult())) return;
        mapper.update(null, new UpdateWrapper<QcInspection>()
                .eq("id", ins.getId())
                .set("result", "PENDING")
                .set("qualified_qty", 0)
                .set("defect_qty", 0)
                .set("conclusion", "检验项已变更，需重新判定"));
        ins.setResult("PENDING");
        // 已在终检 PASS 时同步过追溯合格，退回待判定后必须把序列号与工序记录恢复为待检
        if ("FINAL".equals(ins.getInspType()) && ins.getStepId() != null) {
            productionService.syncFinalInspectionTrace(ins, "PENDING");
        }
    }

    @Override
    protected String saveMessage() {
        return "检验单已保存";
    }

    /** 检验项明细。 */
    @GetMapping("/items/{inspectionId}")
    public R<List<QcInspectionItem>> items(@PathVariable Long inspectionId) {
        return R.ok(itemMapper.selectList(new QueryWrapper<QcInspectionItem>()
                .eq("inspection_id", inspectionId).orderByAsc("id")));
    }

    /** 保存检验项并自动判定。 */
    @PostMapping("/item/save")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public R<QcInspectionItem> saveItem(@RequestBody QcInspectionItem item) {
        Long inspectionId;
        if (item.getId() != null) {
            QcInspectionItem old = itemMapper.selectById(item.getId());
            if (old == null) throw new BizException(BizException.NOT_FOUND, "检验项不存在：" + item.getId());
            inspectionId = old.getInspectionId();
            // 归属以数据库为准：不能通过请求体改 inspectionId 把已完工检验项挪到未完工检验单来绕过锁定
            if (item.getInspectionId() != null && !item.getInspectionId().equals(inspectionId)) {
                throw new BizException(BizException.CONFLICT, "不能修改检验项所属的检验单");
            }
            item.setInspectionId(inspectionId);
        } else {
            inspectionId = item.getInspectionId();
        }
        if (inspectionId == null) throw new BizException("缺少所属检验单");
        QcInspection probe = mapper.selectById(inspectionId);
        if (probe == null) throw new BizException(BizException.NOT_FOUND, "检验单不存在：" + inspectionId);
        QcInspection ins = lockInspection(probe);
        if (ins == null) throw new BizException(BizException.NOT_FOUND, "检验单不存在：" + inspectionId);
        requireUnlocked(ins);
        if (item.getMeasureValue() != null && item.getNominalValue() != null) {
            double v = item.getMeasureValue().doubleValue();
            double nominal = item.getNominalValue().doubleValue();
            // 公差按「偏差量」处理，上下偏差统一取绝对值：无论录入 +0.02 还是 -0.02 都能得到正确区间
            double upper = item.getUpperTol() == null ? 0 : Math.abs(item.getUpperTol().doubleValue());
            double lower = item.getLowerTol() == null ? 0 : Math.abs(item.getLowerTol().doubleValue());
            double up = nominal + upper;
            double low = nominal - lower;
            item.setResult(v <= up && v >= low ? "PASS" : "FAIL");
        } else {
            // 没有实测值就是待判定：即使客户端带了 PASS/FAIL 也不能采信
            item.setResult("PENDING");
        }
        if (item.getId() == null) {
            itemMapper.insert(item);
        } else {
            Long exists = itemMapper.selectCount(new QueryWrapper<QcInspectionItem>()
                    .eq("id", item.getId()));
            if (exists == null || exists == 0) {
                throw new BizException(BizException.NOT_FOUND, "检验项不存在：" + item.getId());
            }
            itemMapper.updateById(item);
            if (item.getMeasureValue() == null) {
                // updateById 默认跳过 null 字段：必须显式把旧的实测值清空，否则数据库仍保留上次的读数
                itemMapper.update(null, new UpdateWrapper<QcInspectionItem>()
                        .eq("id", item.getId())
                        .set("measure_value", null)
                        .set("result", "PENDING"));
            }
        }
        revertJudgedInspection(ins);
        return R.ok("已保存", item);
    }

    @DeleteMapping("/item/delete/{id}")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public R<Void> deleteItem(@PathVariable Long id) {
        QcInspectionItem item = itemMapper.selectById(id);
        if (item == null) return R.ok("删除成功", null);
        QcInspection ins = null;
        if (item.getInspectionId() != null) {
            QcInspection probe = mapper.selectById(item.getInspectionId());
            if (probe != null) {
                ins = lockInspection(probe);
                if (ins != null) requireUnlocked(ins);
            }
        }
        itemMapper.deleteById(id);
        revertJudgedInspection(ins);
        return R.ok("删除成功", null);
    }

    /** 删除检验单：已完工检验单禁止删除，删除时同步清理检验项避免残留。 */
    @Override
    @DeleteMapping("/delete/{id}")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public R<Void> delete(@PathVariable Long id) {
        QcInspection probe = mapper.selectById(id);
        if (probe == null) return R.ok("删除成功", null);
        QcInspection ins = lockInspection(probe);
        if (ins != null) {
            requireUnlocked(ins);
            if ("FINAL".equals(ins.getInspType())) {
                requireFinalInspectionRemains(ins.getStepId(), Set.of(id));
            }
            itemMapper.delete(new QueryWrapper<QcInspectionItem>().eq("inspection_id", id));
            mapper.deleteById(id);
            afterFinalInspectionDeleted(ins);
        }
        return R.ok("删除成功", null);
    }

    /**
     * 检验中的工序必须至少保留一张终检单作为判定入口；
     * 删除唯一一张待判定终检单会让工序停在 INSPECTING 且无单可判，成为流程死点。
     */
    private void requireFinalInspectionRemains(Long stepId, Collection<Long> deletingIds) {
        if (stepId == null) return;
        ProdOrderStep step = stepMapper.selectById(stepId);
        if (step == null || !"INSPECTING".equals(step.getStatus())) return;
        QueryWrapper<QcInspection> qw = new QueryWrapper<QcInspection>()
                .eq("step_id", stepId).eq("insp_type", "FINAL");
        if (deletingIds != null && !deletingIds.isEmpty()) qw.notIn("id", deletingIds);
        Long remaining = mapper.selectCount(qw);
        if (remaining == null || remaining == 0) {
            throw new BizException(BizException.CONFLICT,
                    "工序「" + step.getProcName() + "」正在检验中，不能删除唯一的终检单，否则无法判定放行");
        }
    }

    /**
     * 删除终检单后的统一收尾：
     * 1. 按剩余终检单重新同步被删序列号的追溯结论；
     * 2. 若该工序剩余终检单已全部 PASS（例如删掉了最后一张待判定单），立即补做放行，
     *    让工序与订单完工、追溯同步合格，而不是必须重新提交一次 PASS。
     */
    private void afterFinalInspectionDeleted(QcInspection deleted) {
        if (deleted == null || !"FINAL".equals(deleted.getInspType()) || deleted.getStepId() == null) return;
        if ("PASS".equals(deleted.getResult()) || "FAIL".equals(deleted.getResult())) {
            QueryWrapper<QcInspection> qw = new QueryWrapper<QcInspection>()
                    .eq("step_id", deleted.getStepId()).eq("insp_type", "FINAL");
            if (deleted.getSnCode() != null) {
                qw.eq("sn_code", deleted.getSnCode());
            } else if (deleted.getOrderId() != null) {
                qw.eq("order_id", deleted.getOrderId());
            }
            List<QcInspection> remaining = mapper.selectList(qw);
            String result;
            if (remaining.isEmpty()) result = "PENDING";
            else if (remaining.stream().anyMatch(i -> "FAIL".equals(i.getResult()))) result = "FAIL";
            else if (remaining.stream().allMatch(i -> "PASS".equals(i.getResult()))) result = "PASS";
            else result = "PENDING";
            productionService.syncFinalInspectionTrace(deleted, result);
        }
        List<QcInspection> remainingStepFinals = mapper.selectList(new QueryWrapper<QcInspection>()
                .eq("step_id", deleted.getStepId()).eq("insp_type", "FINAL"));
        if (remainingStepFinals.isEmpty()) return;
        if (!remainingStepFinals.stream().allMatch(i -> "PASS".equals(i.getResult()))) return;
        for (QcInspection passedIns : remainingStepFinals) {
            productionService.syncFinalInspectionTrace(passedIns, "PASS");
        }
        ProdOrderStep step = stepMapper.selectById(deleted.getStepId());
        if (step != null && "INSPECTING".equals(step.getStatus())) {
            double plan = step.getPlanQty() == null ? 0 : step.getPlanQty().doubleValue();
            double fin = step.getFinishedQty() == null ? 0 : step.getFinishedQty().doubleValue();
            if (fin + 1e-9 >= plan) {
                productionService.finishStepAfterInspection(step.getId());
            } else {
                productionService.reopenStepAfterInspection(step.getId());
            }
        }
    }

    /** 批量删除检验单：工单与检验单均按 ID 升序加锁；任一检验单已完工则整批回滚。 */
    @Override
    @PostMapping("/delete/batch")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public R<Void> deleteBatch(@RequestBody List<Long> ids) {
        Set<Long> inspectionIds = new TreeSet<>();
        if (ids != null) {
            for (Long id : ids) if (id != null) inspectionIds.add(id);
        }
        if (inspectionIds.isEmpty()) return R.ok("批量删除成功", null);
        List<QcInspection> probes = mapper.selectBatchIds(inspectionIds);
        Set<Long> orderIds = new TreeSet<>();
        for (QcInspection p : probes) {
            Long orderId = orderIdOf(p);
            if (orderId != null) orderIds.add(orderId);
        }
        for (Long orderId : orderIds) productionService.lockOrderForInspection(orderId);
        List<QcInspection> deletedInspections = new ArrayList<>();
        for (Long id : inspectionIds) {
            QcInspection ins = mapper.selectOne(new QueryWrapper<QcInspection>()
                    .eq("id", id).last("FOR UPDATE"));
            if (ins != null) {
                requireUnlocked(ins);
                deletedInspections.add(ins);
            }
        }
        Set<Long> checkedSteps = new HashSet<>();
        for (QcInspection ins : deletedInspections) {
            if ("FINAL".equals(ins.getInspType()) && ins.getStepId() != null
                    && checkedSteps.add(ins.getStepId())) {
                requireFinalInspectionRemains(ins.getStepId(), inspectionIds);
            }
        }
        for (Long id : inspectionIds) {
            itemMapper.delete(new QueryWrapper<QcInspectionItem>().eq("inspection_id", id));
        }
        mapper.deleteBatchIds(inspectionIds);
        for (QcInspection deleted : deletedInspections) afterFinalInspectionDeleted(deleted);
        return R.ok("批量删除成功", null);
    }

    /** 一键创建首件检验单（带出该工序的常用检验项模板）。 */
    @PostMapping("/firstArticle/{stepId}")
    @Transactional
    public R<QcInspection> firstArticle(@PathVariable Long stepId, @RequestParam(required = false) String snCode) {
        ProdOrderStep step = stepMapper.selectById(stepId);
        if (step == null) throw new BizException("工序任务不存在");
        MdMachine machine = step.getMachineId() == null ? null : machineMapper.selectById(step.getMachineId());

        QcInspection ins = new QcInspection();
        ins.setInspNo(CodeGen.next("QC"));
        ins.setInspType("FIRST");
        ins.setOrderId(step.getOrderId());
        ins.setOrderNo(step.getOrderNo());
        ins.setStepId(step.getId());
        ins.setProcName(step.getProcName());
        ins.setMachineId(step.getMachineId());
        ins.setMachineCode(step.getMachineCode());
        ins.setSnCode(snCode);
        ins.setSampleQty(1);
        ins.setQualifiedQty(0);
        ins.setDefectQty(0);
        ins.setResult("PENDING");
        ins.setInspector(UserContext.realName());
        ins.setInspTime(LocalDateTime.now());
        ins.setConclusion("首件检验进行中");
        mapper.insert(ins);

        // 尚未录入实测值，不能预设为合格（否则不测量直接提交判定也会全部 PASS）
        QcInspectionTemplates.insertDefaultItems(itemMapper, ins.getId());
        return R.ok("首件检验单已创建（机床：" + (machine == null ? "未分配" : machine.getMacName()) + "）", ins);
    }

    /** 提交判定：根据检验项结果汇总检验单结论。 */
    @PostMapping("/judge/{id}")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public R<QcInspection> judge(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        QcInspection probe = mapper.selectById(id);
        if (probe == null) throw new BizException("检验单不存在");
        // 先锁工单再锁检验单，然后才读取检验项与判定：与 saveItem / deleteItem 串行化，
        // 避免判定读到旧 PASS 放行后，并发写入又把实测值改成 FAIL。
        QcInspection ins = lockInspection(probe);
        if (ins == null) throw new BizException("检验单不存在");
        requireUnlocked(ins);
        List<QcInspectionItem> items = itemMapper.selectList(new QueryWrapper<QcInspectionItem>()
                .eq("inspection_id", id));
        if (items.isEmpty()) throw new BizException("该检验单还没有检验项，无法判定");
        long noMeasure = items.stream().filter(i -> i.getMeasureValue() == null).count();
        if (noMeasure > 0) throw new BizException("还有 " + noMeasure + " 项检验项未录入实测值，无法判定");
        long pending = items.stream()
                .filter(i -> !"PASS".equals(i.getResult()) && !"FAIL".equals(i.getResult())).count();
        if (pending > 0) throw new BizException("还有 " + pending + " 项检验项结果无效（既非 PASS 也非 FAIL），无法判定");
        long fail = items.stream().filter(i -> "FAIL".equals(i.getResult())).count();
        ins.setResult(fail == 0 ? "PASS" : "FAIL");
        // 不良数量按抽样件数口径统计：多个检验项超差仍只代表当前样品不合格，不能超过 sampleQty
        int sampleQty = Math.max(1, ins.getSampleQty() == null ? items.size() : ins.getSampleQty());
        int defectQty = fail == 0 ? 0 : (int) Math.min(sampleQty, fail);
        ins.setDefectQty(defectQty);
        ins.setQualifiedQty(sampleQty - defectQty);
        ins.setConclusion(fail == 0
                ? "全部检验项合格，判定合格，允许继续加工"
                : "存在 " + fail + " 项超差，判定不合格，须停线处理并开具不合格品处置单");
        if (body != null && body.get("conclusion") != null) ins.setConclusion(String.valueOf(body.get("conclusion")));
        mapper.updateById(ins);

        /*
         * 判定合格 → 放行检验工序：
         *   · 只有终检单（FINAL）PASS 才能放行 INSPECTING 的工序；首件 / 巡检 PASS 不能替代终检；
         *   · 同一工序只要还有其它未通过（PENDING / FAIL）的终检单，暂不放行；
         *   · 数量已报满的检验工序 → 置 FINISHED 并联动订单完工；
         *   · 尚未报满的（提前完工）→ 工序回到 RUNNING 并重开派工单，允许继续补报。
         */
        if ("FINAL".equals(ins.getInspType()) && ins.getStepId() != null) {
            if ("FAIL".equals(ins.getResult())) {
                productionService.syncFinalInspectionTrace(ins, "FAIL");
            } else if ("PASS".equals(ins.getResult())) {
                Long otherFinalNotPass = mapper.selectCount(new QueryWrapper<QcInspection>()
                        .eq("step_id", ins.getStepId()).eq("insp_type", "FINAL")
                        .ne("id", ins.getId())
                        .and(w -> w.isNull("result").or().ne("result", "PASS")));
                if (otherFinalNotPass != null && otherFinalNotPass > 0) {
                    return R.ok("判定完成：PASS（该工序仍有未通过的终检单，暂不放行）", ins);
                }
                // 同工序可能存在多张终检单（分别绑定不同序列号）：全部通过放行时一并同步，
                // 否则先判定的序列号会一直停留在「待检」
                productionService.syncFinalInspectionTrace(ins, "PASS");
                List<QcInspection> otherPassedFinals = mapper.selectList(new QueryWrapper<QcInspection>()
                        .eq("step_id", ins.getStepId()).eq("insp_type", "FINAL")
                        .eq("result", "PASS").ne("id", ins.getId()));
                for (QcInspection passedIns : otherPassedFinals) {
                    productionService.syncFinalInspectionTrace(passedIns, "PASS");
                }
                ProdOrderStep step = stepMapper.selectById(ins.getStepId());
                if (step != null && "INSPECTING".equals(step.getStatus())) {
                    double plan = step.getPlanQty() == null ? 0 : step.getPlanQty().doubleValue();
                    double fin = step.getFinishedQty() == null ? 0 : step.getFinishedQty().doubleValue();
                    if (fin + 1e-9 >= plan) {
                        productionService.finishStepAfterInspection(step.getId());
                    } else {
                        productionService.reopenStepAfterInspection(step.getId());
                    }
                }
            }
        }
        return R.ok("判定完成：" + ins.getResult(), ins);
    }

    /** 检验合格率统计（按类型、按机床、按天）。 */
    @GetMapping("/statistics")
    public R<Map<String, Object>> statistics(@RequestParam(defaultValue = "14") int days) {
        int span = Math.max(1, Math.min(days, 365));
        LocalDateTime to = LocalDateTime.now();
        LocalDateTime from = LocalDate.now().minusDays(span - 1L).atStartOfDay();
        List<QcInspection> list = mapper.selectList(new QueryWrapper<QcInspection>()
                .ge("insp_time", from).le("insp_time", to).orderByAsc("insp_time"));

        Map<String, int[]> byType = new LinkedHashMap<>();
        Map<String, int[]> byMachine = new LinkedHashMap<>();
        Map<String, int[]> byDay = new java.util.TreeMap<>();
        for (QcInspection i : list) {
            boolean passFlag = "PASS".equals(i.getResult());
            boolean failFlag = "FAIL".equals(i.getResult());
            // 待判定（PENDING）还没有结论，不参与合格率计算
            if (!passFlag && !failFlag) continue;
            int pass = passFlag ? 1 : 0;
            String t = switch (i.getInspType() == null ? "" : i.getInspType()) {
                case "FIRST" -> "首件检验";
                case "PATROL" -> "巡检";
                case "FINAL" -> "终检";
                default -> "其他";
            };
            byType.computeIfAbsent(t, k -> new int[2]);
            byType.get(t)[0] += pass;
            byType.get(t)[1] += 1;
            byMachine.computeIfAbsent(i.getMachineCode() == null ? "-" : i.getMachineCode(), k -> new int[2]);
            byMachine.get(i.getMachineCode() == null ? "-" : i.getMachineCode())[0] += pass;
            byMachine.get(i.getMachineCode() == null ? "-" : i.getMachineCode())[1] += 1;
            if (i.getInspTime() != null) {
                String d = i.getInspTime().toLocalDate().toString();
                byDay.computeIfAbsent(d, k -> new int[2]);
                byDay.get(d)[0] += pass;
                byDay.get(d)[1] += 1;
            }
        }
        long passCount = list.stream().filter(i -> "PASS".equals(i.getResult())).count();
        long failCount = list.stream().filter(i -> "FAIL".equals(i.getResult())).count();
        long judged = passCount + failCount;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("days", span);
        result.put("total", list.size());
        result.put("passCount", passCount);
        result.put("failCount", failCount);
        result.put("passRate", judged == 0 ? 0 : Math.round(passCount * 1000.0 / judged) / 10.0);
        result.put("byType", ratio(byType, "type"));
        result.put("byMachine", ratio(byMachine, "machine"));
        result.put("byDay", ratio(byDay, "day"));
        return R.ok(result);
    }

    private List<Map<String, Object>> ratio(Map<String, int[]> map, String keyName) {
        List<Map<String, Object>> list = new ArrayList<>();
        map.forEach((k, v) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put(keyName, k);
            m.put("pass", v[0]);
            m.put("total", v[1]);
            m.put("rate", v[1] == 0 ? 0 : Math.round(v[0] * 1000.0 / v[1]) / 10.0);
            list.add(m);
        });
        return list;
    }
}
