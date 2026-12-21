package com.mesmax;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mesmax.board.MachineSimulator;
import com.mesmax.boot.SqlBootstrap;
import com.mesmax.common.BizException;
import com.mesmax.common.CodeGen;
import com.mesmax.common.DateTimes;
import com.mesmax.common.PermRegistry;
import com.mesmax.equipment.EquipmentController;
import com.mesmax.entity.*;
import com.mesmax.mapper.*;
import com.mesmax.production.DispatchController;
import com.mesmax.production.OrderController;
import com.mesmax.production.ProductionService;
import com.mesmax.production.ScheduleController;
import com.mesmax.production.StopController;
import com.mesmax.production.TerminalController;
import com.mesmax.quality.QualityController;
import com.mesmax.report.StatsController;
import com.mesmax.system.SystemController;
import com.mesmax.tooling.ToolController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 工业可用回归：针对复测中发现的并发、单号、状态机、检验、交期等缺陷的端到端校验。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:mesmax_regression;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.h2.console.enabled=false",
        "mes-max.demo-data.enabled=false",
        "mes-max.simulator.enabled=false"
})
class IndustrialRegressionTest {

    @Autowired ProdOrderMapper orderMapper;
    @Autowired ProdOrderStepMapper stepMapper;
    @Autowired ProdDispatchMapper dispatchMapper;
    @Autowired ProdTaskReportMapper reportMapper;
    @Autowired ProdMachineStatusLogMapper statusLogMapper;
    @Autowired MdMachineMapper machineMapper;
    @Autowired MdMaterialMapper materialMapper;
    @Autowired MdRoutingMapper routingMapper;
    @Autowired MdRoutingStepMapper routingStepMapper;
    @Autowired MdBomMapper bomMapper;
    @Autowired MdBomItemMapper bomItemMapper;
    @Autowired QcInspectionMapper qcInspectionMapper;
    @Autowired QcInspectionItemMapper qcInspectionItemMapper;
    @Autowired ToolLedgerMapper toolMapper;
    @Autowired ToolGrindMapper grindMapper;
    @Autowired ToolUsageMapper toolUsageMapper;
    @Autowired SysUserMapper userMapper;
    @Autowired SysRoleMapper roleMapper;
    @Autowired DataSource dataSource;
    @Autowired ObjectMapper objectMapper;
    @Autowired ProductionService productionService;
    @Autowired OrderController orderController;
    @Autowired QualityController qualityController;
    @Autowired StatsController statsController;
    @Autowired ScheduleController scheduleController;
    @Autowired StopController stopController;
    @Autowired TerminalController terminalController;
    @Autowired SystemController systemController;
    @Autowired ToolController toolController;
    @Autowired MachineSimulator machineSimulator;
    @Autowired EquipmentController equipmentController;
    @Autowired DispatchController dispatchController;
    @Autowired EqFaultMapper faultMapper;
    @Autowired EqMaintPlanMapper maintPlanMapper;
    @Autowired EqMaintOrderMapper maintOrderMapper;
    @Autowired SqlBootstrap sqlBootstrap;

    // ------------------------------------------------------------------
    // P1: 同机开工互斥 / 接单回退 / 报工绕过
    // ------------------------------------------------------------------
    @Test
    void concurrentStartWorkOnlyOneWins() throws Exception {
        MdMachine machine = machineMapper.selectList(null).get(0);
        String originalRunState = machine.getRunState();
        String originalStatus = machine.getStatus();
        List<Long> orderIds = new ArrayList<>();
        List<Long> stepIds = new ArrayList<>();
        List<Long> dispatchIds = new ArrayList<>();
        List<String> orderNos = new ArrayList<>();
        String tag = "T-CONC-" + System.nanoTime();
        try {
            for (int i = 0; i < 6; i++) {
                ProdOrder o = new ProdOrder();
                o.setOrderNo(tag + "-" + i);
                orderNos.add(o.getOrderNo());
                o.setPlanQty(BigDecimal.TEN);
                o.setFinishedQty(BigDecimal.ZERO);
                o.setQualifiedQty(BigDecimal.ZERO);
                o.setDefectQty(BigDecimal.ZERO);
                o.setStatus("IN_PROGRESS");
                o.setProductName("并发测试件");
                orderMapper.insert(o);
                orderIds.add(o.getId());

                ProdOrderStep s = new ProdOrderStep();
                s.setOrderId(o.getId());
                s.setOrderNo(o.getOrderNo());
                s.setSeqNo(1);
                s.setProcName("车削");
                s.setMachineId(machine.getId());
                s.setMachineCode(machine.getMacCode());
                s.setPlanQty(BigDecimal.TEN);
                s.setFinishedQty(BigDecimal.ZERO);
                s.setDefectQty(BigDecimal.ZERO);
                s.setQualifiedQty(BigDecimal.ZERO);
                s.setIsInspection(0);
                s.setStatus("DISPATCHED");
                stepMapper.insert(s);
                stepIds.add(s.getId());

                ProdDispatch d = new ProdDispatch();
                d.setDispatchNo(tag + "-DP-" + i);
                d.setOrderId(o.getId());
                d.setOrderNo(o.getOrderNo());
                d.setStepId(s.getId());
                d.setSeqNo(1);
                d.setProcName("车削");
                d.setMachineId(machine.getId());
                d.setMachineCode(machine.getMacCode());
                d.setPlanQty(BigDecimal.TEN);
                d.setDispatchTime(LocalDateTime.now());
                d.setStatus("DISPATCHED");
                dispatchMapper.insert(d);
                dispatchIds.add(d.getId());
            }

            ExecutorService pool = Executors.newFixedThreadPool(6);
            CountDownLatch ready = new CountDownLatch(6);
            CountDownLatch go = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(6);
            AtomicInteger success = new AtomicInteger();
            AtomicInteger conflict = new AtomicInteger();
            for (Long id : dispatchIds) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        productionService.startWork(id, null);
                        success.incrementAndGet();
                    } catch (BizException e) {
                        conflict.incrementAndGet();
                    } catch (Exception e) {
                        // 其它异常不算通过
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            assertTrue(done.await(20, TimeUnit.SECONDS));
            pool.shutdownNow();

            assertEquals(1, success.get(), "同机并发开工只能有一张成功");
            assertEquals(5, conflict.get(), "其余并发开工应全部被 409 拦截");
            Long running = dispatchMapper.selectCount(new QueryWrapper<ProdDispatch>()
                    .eq("machine_id", machine.getId()).eq("status", "RUNNING")
                    .in("id", dispatchIds));
            assertEquals(1L, running);

            Long runningId = dispatchMapper.selectList(new QueryWrapper<ProdDispatch>()
                    .in("id", dispatchIds).eq("status", "RUNNING")).get(0).getId();
            Long otherId = dispatchIds.stream().filter(id -> !id.equals(runningId)).findFirst().orElseThrow();

            // 正在加工的派工单不能被重新接单打回 RECEIVED
            assertThrows(BizException.class, () -> productionService.receiveDispatch(runningId));
            assertEquals("RUNNING", dispatchMapper.selectById(runningId).getStatus());

            // 报工也不能绕过同机互斥把另一张派工单推进到 RUNNING
            ProductionService.ReportRequest req = new ProductionService.ReportRequest(
                    otherId, BigDecimal.ONE, BigDecimal.ZERO, null, null, null, null, null, null, null,
                    null, null, null, null);
            assertThrows(BizException.class, () -> productionService.reportWork(req, false));
            assertEquals("DISPATCHED", dispatchMapper.selectById(otherId).getStatus());
        } finally {
            for (Long id : dispatchIds) reportMapper.delete(new QueryWrapper<ProdTaskReport>().eq("dispatch_id", id));
            if (!orderNos.isEmpty()) {
                statusLogMapper.delete(new QueryWrapper<ProdMachineStatusLog>().in("order_no", orderNos));
            }
            for (Long id : dispatchIds) dispatchMapper.deleteById(id);
            for (Long id : stepIds) stepMapper.deleteById(id);
            for (Long id : orderIds) orderMapper.deleteById(id);
            MdMachine restore = machineMapper.selectById(machine.getId());
            if (restore != null) {
                restore.setRunState(originalRunState);
                restore.setStatus(originalStatus);
                machineMapper.updateById(restore);
            }
        }
    }

    // ------------------------------------------------------------------
    // P1: 升级 / 降级撞单号
    // ------------------------------------------------------------------
    @Test
    void codeGenAlignsWithExistingNumbersAndRecoversFromFallback() throws Exception {
        String url = "jdbc:h2:mem:codegen_regression;DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE sys_sequence (seq_key VARCHAR(64) PRIMARY KEY, seq_value BIGINT NOT NULL DEFAULT 0, update_time DATETIME)");
            st.execute("CREATE TABLE prod_order (id BIGINT AUTO_INCREMENT PRIMARY KEY, order_no VARCHAR(40))");
        }
        javax.sql.DataSource isolated = new javax.sql.DataSource() {
            @Override public Connection getConnection() throws java.sql.SQLException {
                return DriverManager.getConnection(url, "sa", "");
            }
            @Override public Connection getConnection(String u, String p) throws java.sql.SQLException {
                return getConnection();
            }
            @Override public java.io.PrintWriter getLogWriter() { return null; }
            @Override public void setLogWriter(java.io.PrintWriter out) { }
            @Override public void setLoginTimeout(int seconds) { }
            @Override public int getLoginTimeout() { return 0; }
            @Override public java.util.logging.Logger getParentLogger() { return null; }
            @Override public <T> T unwrap(Class<T> iface) { return null; }
            @Override public boolean isWrapperFor(Class<?> iface) { return false; }
        };
        String day = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        String head = "WO" + day;
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("INSERT INTO prod_order (order_no) VALUES ('" + head + "0001'), ('" + head + "0009'), ('" + head + "-CUSTOM')");
        }
        try {
            CodeGen.configure(isolated);
            // 升级老库：序列表为空但业务表已有 0009 → 首张必须发 0010
            assertEquals(head + "0010", CodeGen.next("WO"));

            // 序列表落后于业务表时，启动对账把序号抬到最大单号
            try (Connection conn = DriverManager.getConnection(url, "sa", "");
                 Statement st = conn.createStatement()) {
                st.execute("DELETE FROM sys_sequence");
                st.execute("INSERT INTO prod_order (order_no) VALUES ('" + head + "0015')");
            }
            CodeGen.reconcile();
            assertEquals(head + "0016", CodeGen.next("WO"));

            // 序列表不可用 → 降级发号；恢复后必须跳过错号段，不能与已发出的降级单号重复
            try (Connection conn = DriverManager.getConnection(url, "sa", "");
                 Statement st = conn.createStatement()) {
                st.execute("DROP TABLE sys_sequence");
            }
            String fallback = CodeGen.next("WO");
            assertTrue(fallback.startsWith(head));
            long fallbackSeq = Long.parseLong(fallback.substring(head.length()));
            assertTrue(fallbackSeq >= 900001, "降级发号应落在高位号段");
            try (Connection conn = DriverManager.getConnection(url, "sa", "");
                 Statement st = conn.createStatement()) {
                st.execute("INSERT INTO prod_order (order_no) VALUES ('" + fallback + "')");
                st.execute("CREATE TABLE sys_sequence (seq_key VARCHAR(64) PRIMARY KEY, seq_value BIGINT NOT NULL DEFAULT 0, update_time DATETIME)");
            }
            String recovered = CodeGen.next("WO");
            long recoveredSeq = Long.parseLong(recovered.substring(head.length()));
            assertTrue(recoveredSeq > fallbackSeq, "恢复数据库取号必须越过降级已发单号");
            assertEquals(head + String.format("%04d", recoveredSeq + 1), CodeGen.next("WO"));
        } finally {
            CodeGen.configure(dataSource);
        }
    }

    @Test
    void codeGenConcurrentCallsProduceUniqueNumbers() throws Exception {
        String url = "jdbc:h2:mem:codegen_concurrent;DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE sys_sequence (seq_key VARCHAR(64) PRIMARY KEY, seq_value BIGINT NOT NULL DEFAULT 0, update_time DATETIME)");
            st.execute("CREATE TABLE prod_order (id BIGINT AUTO_INCREMENT PRIMARY KEY, order_no VARCHAR(40))");
        }
        javax.sql.DataSource isolated = new javax.sql.DataSource() {
            @Override public Connection getConnection() throws java.sql.SQLException { return DriverManager.getConnection(url, "sa", ""); }
            @Override public Connection getConnection(String u, String p) throws java.sql.SQLException { return getConnection(); }
            @Override public java.io.PrintWriter getLogWriter() { return null; }
            @Override public void setLogWriter(java.io.PrintWriter out) { }
            @Override public void setLoginTimeout(int seconds) { }
            @Override public int getLoginTimeout() { return 0; }
            @Override public java.util.logging.Logger getParentLogger() { return null; }
            @Override public <T> T unwrap(Class<T> iface) { return null; }
            @Override public boolean isWrapperFor(Class<?> iface) { return false; }
        };
        try {
            CodeGen.configure(isolated);
            int n = 24;
            ExecutorService pool = Executors.newFixedThreadPool(8);
            CountDownLatch start = new CountDownLatch(1);
            List<java.util.concurrent.Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return CodeGen.next("WO");
                }));
            }
            start.countDown();
            Set<String> codes = new HashSet<>();
            for (java.util.concurrent.Future<String> f : futures) codes.add(f.get(20, TimeUnit.SECONDS));
            pool.shutdownNow();
            assertEquals(n, codes.size(), "并发取号不能重复：" + codes);
            assertTrue(codes.stream().allMatch(c -> c.matches("WO\\d{8}\\d{4}")), "并发取号应全为数据库连续号：" + codes);
        } finally {
            CodeGen.configure(dataSource);
        }
    }

    // ------------------------------------------------------------------
    // P1: 工单保存 / 状态接口 / 取消清理
    // ------------------------------------------------------------------
    @Test
    @Transactional
    void orderStatusGuardsAndCancelCleansUp() {
        MdRouting routing = routingMapper.selectList(null).get(0);
        MdMachine machine = machineMapper.selectList(null).get(0);

        ProdOrder order = new ProdOrder();
        order.setProductMatId(routing.getProductMatId());
        order.setRoutingId(routing.getId());
        order.setPlanQty(BigDecimal.TEN);
        order.setPlanStart(LocalDateTime.now().plusHours(1));
        order.setPlanEnd(LocalDateTime.now().plusDays(2));
        order.setPriority("中");
        ProdOrder saved = orderController.save(order).getData();
        assertEquals("PENDING", saved.getStatus());

        // /order/save 不能把在制工单直接写成 FINISHED
        ProdOrder edit = new ProdOrder();
        edit.setId(saved.getId());
        edit.setStatus("FINISHED");
        assertThrows(BizException.class, () -> orderController.save(edit));

        // 状态接口不能把 IN_PROGRESS 退回 PENDING
        saved.setStatus("IN_PROGRESS");
        orderMapper.updateById(saved);
        assertThrows(BizException.class, () -> orderController.changeStatus(saved.getId(), "PENDING"));

        // 下达 → 派工 → 取消：未开工的工序与派工单一并取消，终端与采集器都不再显示
        ProdOrder o2 = new ProdOrder();
        o2.setProductMatId(routing.getProductMatId());
        o2.setRoutingId(routing.getId());
        o2.setPlanQty(BigDecimal.TEN);
        o2.setPlanStart(LocalDateTime.now().plusHours(1));
        o2.setPlanEnd(LocalDateTime.now().plusDays(2));
        o2.setPriority("中");
        ProdOrder saved2 = orderController.save(o2).getData();
        productionService.releaseOrder(saved2.getId());
        ProdOrderStep step = stepMapper.selectList(new QueryWrapper<ProdOrderStep>()
                .eq("order_id", saved2.getId()).orderByAsc("seq_no")).get(0);
        ProdDispatch dispatch = productionService.createDispatch(step.getId(), machine.getId(), null, null, step.getPlanQty());
        assertEquals("DISPATCHED", dispatchMapper.selectById(dispatch.getId()).getStatus());
        assertEquals("IN_PROGRESS", orderMapper.selectById(saved2.getId()).getStatus());

        orderController.changeStatus(saved2.getId(), "CANCELED");
        assertEquals("CANCELED", stepMapper.selectById(step.getId()).getStatus());
        assertEquals("CANCELED", dispatchMapper.selectById(dispatch.getId()).getStatus());
        @SuppressWarnings("unchecked")
        Map<String, Object> tasks = terminalController.tasks(machine.getId(), null).getData();
        List<ProdDispatch> pending = (List<ProdDispatch>) tasks.get("pending");
        assertTrue(pending.stream().noneMatch(d -> d.getId().equals(dispatch.getId())));

        ReflectionTestUtils.invokeMethod(machineSimulator, "refreshContext");
        @SuppressWarnings("unchecked")
        Map<Long, ProdOrderStep> running = (Map<Long, ProdOrderStep>) ReflectionTestUtils.getField(machineSimulator, "runningByMachine");
        assertNotNull(running);
        assertTrue(running.values().stream().noneMatch(s -> s.getOrderId().equals(saved2.getId())));
    }

    // ------------------------------------------------------------------
    // P1: 缺实测值不能放行 / 清空实测值要落库
    // ------------------------------------------------------------------
    @Test
    @Transactional
    void qualityRequiresMeasureValueAndClearsOldValue() {
        QcInspection ins = new QcInspection();
        ins.setInspNo("QC-T-" + System.nanoTime());
        ins.setInspType("FINAL");
        ins.setResult("PENDING");
        ins.setSampleQty(1);
        ins.setInspTime(LocalDateTime.now());
        qcInspectionMapper.insert(ins);

        QcInspectionItem a = new QcInspectionItem();
        a.setInspectionId(ins.getId());
        a.setItemName("外圆直径");
        a.setItemType("DIM");
        a.setNominalValue(new BigDecimal("45"));
        a.setUpperTol(new BigDecimal("0.02"));
        a.setLowerTol(new BigDecimal("-0.02"));
        a.setMeasureValue(new BigDecimal("45.00"));
        a.setResult("PASS");
        qcInspectionItemMapper.insert(a);

        QcInspectionItem b = new QcInspectionItem();
        b.setInspectionId(ins.getId());
        b.setItemName("总长");
        b.setItemType("DIM");
        b.setNominalValue(new BigDecimal("120"));
        b.setUpperTol(new BigDecimal("0.10"));
        b.setLowerTol(new BigDecimal("-0.10"));
        b.setMeasureValue(new BigDecimal("120.05"));
        b.setResult("PASS");
        qcInspectionItemMapper.insert(b);

        // 清空实测值：数据库必须真的清空且结果回到 PENDING，而不是保留旧读数与 PASS
        a.setMeasureValue(null);
        qualityController.saveItem(a);
        QcInspectionItem reloaded = qcInspectionItemMapper.selectById(a.getId());
        assertNull(reloaded.getMeasureValue());
        assertEquals("PENDING", reloaded.getResult());
        assertThrows(BizException.class, () -> qualityController.judge(ins.getId(), null));

        // 即使历史数据里存在 PASS 但实测值为空，也不能通过整单判定
        QcInspectionItem forged = new QcInspectionItem();
        forged.setInspectionId(ins.getId());
        forged.setItemName("端面跳动");
        forged.setItemType("GEO");
        forged.setNominalValue(BigDecimal.ZERO);
        forged.setUpperTol(new BigDecimal("0.02"));
        forged.setLowerTol(new BigDecimal("-0.02"));
        forged.setMeasureValue(null);
        forged.setResult("PASS");
        qcInspectionItemMapper.insert(forged);

        // 补上合法实测值后才能判定
        a.setMeasureValue(new BigDecimal("45.01"));
        a.setResult(null);
        qualityController.saveItem(a);
        assertEquals("PASS", qcInspectionItemMapper.selectById(a.getId()).getResult());
        forged.setMeasureValue(new BigDecimal("0.01"));
        forged.setResult(null);
        qualityController.saveItem(forged);
        assertEquals("PASS", qcInspectionItemMapper.selectById(forged.getId()).getResult());

        QcInspection judged = qualityController.judge(ins.getId(), null).getData();
        assertEquals("PASS", judged.getResult());
    }

    // ------------------------------------------------------------------
    // P1: 交期基准与交期统计口径
    // ------------------------------------------------------------------
    @Test
    @Transactional
    void dueDatePreservedAndDeliveryUsesLastStep() {
        MdRouting routing = routingMapper.selectList(null).get(0);
        LocalDateTime due = LocalDateTime.now().plusDays(2).withNano(0);
        ProdOrder order = new ProdOrder();
        order.setProductMatId(routing.getProductMatId());
        order.setRoutingId(routing.getId());
        order.setPlanQty(BigDecimal.TEN);
        order.setPlanStart(LocalDateTime.now().plusHours(1));
        order.setPlanEnd(due);
        order.setPriority("中");
        ProdOrder saved = orderController.save(order).getData();
        productionService.releaseOrder(saved.getId());
        assertEquals(due, orderMapper.selectById(saved.getId()).getPlanEnd(), "下达/展开工序不能覆盖计划员录入的交期");

        // 交期口径：只取最后一道工序的实际结束时间，前道补报较晚不影响判定
        @SuppressWarnings("unchecked")
        Map<String, Object> before = (Map<String, Object>) statsController.output(7).getData();
        long beforeFinished = ((Number) before.get("finishedOrders")).longValue();
        long beforeTardy = ((Number) before.get("tardyOrders")).longValue();

        ProdOrder finishedOrder = new ProdOrder();
        finishedOrder.setOrderNo("T-DUE-" + System.nanoTime());
        finishedOrder.setPlanQty(BigDecimal.TEN);
        finishedOrder.setFinishedQty(BigDecimal.TEN);
        finishedOrder.setStatus("FINISHED");
        finishedOrder.setPlanEnd(LocalDate.now().atTime(23, 59, 59));
        orderMapper.insert(finishedOrder);
        ProdOrderStep earlyStep = new ProdOrderStep();
        earlyStep.setOrderId(finishedOrder.getId());
        earlyStep.setOrderNo(finishedOrder.getOrderNo());
        earlyStep.setSeqNo(1);
        earlyStep.setProcName("粗车");
        earlyStep.setPlanQty(BigDecimal.TEN);
        earlyStep.setStatus("FINISHED");
        earlyStep.setActualEnd(finishedOrder.getPlanEnd().plusHours(2));
        stepMapper.insert(earlyStep);
        ProdOrderStep lastStep = new ProdOrderStep();
        lastStep.setOrderId(finishedOrder.getId());
        lastStep.setOrderNo(finishedOrder.getOrderNo());
        lastStep.setSeqNo(2);
        lastStep.setProcName("精车");
        lastStep.setPlanQty(BigDecimal.TEN);
        lastStep.setStatus("FINISHED");
        lastStep.setActualEnd(finishedOrder.getPlanEnd().minusMinutes(5));
        stepMapper.insert(lastStep);

        @SuppressWarnings("unchecked")
        Map<String, Object> after = (Map<String, Object>) statsController.output(7).getData();
        assertEquals(beforeFinished + 1, ((Number) after.get("finishedOrders")).longValue());
        assertEquals(beforeTardy, ((Number) after.get("tardyOrders")).longValue(),
                "末道按时完工不应因前道补报较晚被计为逾期");

        // 1 天汇总不能把 98 天前就已逾期的历史工单算进来
        @SuppressWarnings("unchecked")
        Map<String, Object> summaryBefore = (Map<String, Object>) statsController.summary(1).getData();
        long tareBefore = ((Number) ((Map<String, Object>) summaryBefore.get("output")).get("tardyOrders")).longValue();
        ProdOrder ancient = new ProdOrder();
        ancient.setOrderNo("T-OLD-" + System.nanoTime());
        ancient.setPlanQty(BigDecimal.ONE);
        ancient.setStatus("IN_PROGRESS");
        ancient.setPlanEnd(LocalDateTime.now().minusDays(98));
        orderMapper.insert(ancient);
        @SuppressWarnings("unchecked")
        Map<String, Object> summaryAfter = (Map<String, Object>) statsController.summary(1).getData();
        long tareAfter = ((Number) ((Map<String, Object>) summaryAfter.get("output")).get("tardyOrders")).longValue();
        assertEquals(tareBefore, tareAfter, "1 天汇总不应统计窗口外的历史逾期工单");
        @SuppressWarnings("unchecked")
        Map<String, Object> wide = (Map<String, Object>) statsController.output(200).getData();
        assertTrue(((Number) wide.get("tardyOrders")).longValue() >= 1, "窗口放宽后历史逾期工单应被统计");
    }

    // ------------------------------------------------------------------
    // 时间解析严格性 + 排产接口兼容空格格式
    // ------------------------------------------------------------------
    @Test
    void strictDateParsingAndScheduleAcceptsSpaceFormat() throws Exception {
        assertNotNull(DateTimes.parse("2026-03-01 08:30:00"));
        assertNotNull(DateTimes.parse("2026-03-01T08:30:00"));
        assertNotNull(DateTimes.parse("2026-03-01 08:30"));
        assertNotNull(DateTimes.parse("2026-03-01"));
        assertThrows(DateTimeParseException.class, () -> DateTimes.parse("2026-02-30 10:00:00"));

        assertThrows(Exception.class, () -> objectMapper.readValue("{\"planStart\":\"2026-02-30 10:00:00\"}", ProdOrder.class));
        ProdOrder ok = objectMapper.readValue("{\"planStart\":\"2026-03-01 08:30:00\"}", ProdOrder.class);
        assertEquals(LocalDateTime.of(2026, 3, 1, 8, 30), ok.getPlanStart());
        ProdOrder okIso = objectMapper.readValue("{\"planEnd\":\"2026-03-01T09:15:00\"}", ProdOrder.class);
        assertEquals(LocalDateTime.of(2026, 3, 1, 9, 15), okIso.getPlanEnd());

        assertNotNull(scheduleController.machineLoad("2026-03-01 08:00:00", "2026-03-01 18:00:00").getData());
        assertThrows(DateTimeParseException.class,
                () -> scheduleController.machineLoad("2026-02-30 08:00:00", "2026-03-01 18:00:00"));
    }

    // ------------------------------------------------------------------
    // 主数据：启用版本优先于空状态版本；停机默认状态
    // ------------------------------------------------------------------
    @Test
    @Transactional
    void enabledVersionsPreferredAndOpenStopCanClose() {
        String tag = String.valueOf(System.nanoTime());
        MdMaterial product = new MdMaterial();
        product.setMatCode("TMP-" + tag);
        product.setMatName("测试成品" + tag);
        product.setMatType("成品");
        product.setUnit("件");
        product.setStatus(1);
        materialMapper.insert(product);

        MdRouting enabledRouting = new MdRouting();
        enabledRouting.setRoutingCode("TR-E-" + tag);
        enabledRouting.setRoutingName("启用路线");
        enabledRouting.setProductMatId(product.getId());
        enabledRouting.setVersion("A");
        enabledRouting.setStatus(1);
        routingMapper.insert(enabledRouting);
        MdRouting legacyRouting = new MdRouting();
        legacyRouting.setRoutingCode("TR-N-" + tag);
        legacyRouting.setRoutingName("空状态新路线");
        legacyRouting.setProductMatId(product.getId());
        legacyRouting.setVersion("B");
        legacyRouting.setStatus(null);
        routingMapper.insert(legacyRouting);
        routingMapper.update(null, new UpdateWrapper<MdRouting>()
                .eq("id", legacyRouting.getId()).set("status", null));

        ProdOrder order = new ProdOrder();
        order.setProductMatId(product.getId());
        order.setPlanQty(BigDecimal.TEN);
        order.setPriority("中");
        order.setPlanStart(LocalDateTime.now().plusHours(1));
        order.setPlanEnd(LocalDateTime.now().plusDays(2));
        ProdOrder saved = orderController.save(order).getData();
        assertEquals(enabledRouting.getId(), saved.getRoutingId(), "明确启用的工艺路线应优先于更新的空状态版本");

        MdMaterial raw = materialMapper.selectList(null).stream()
                .filter(m -> !"成品".equals(m.getMatType())).findFirst().orElse(product);
        MdBom enabledBom = new MdBom();
        enabledBom.setBomCode("TB-E-" + tag);
        enabledBom.setBomName("启用BOM");
        enabledBom.setProductMatId(product.getId());
        enabledBom.setVersion("A");
        enabledBom.setStatus(1);
        bomMapper.insert(enabledBom);
        MdBom legacyBom = new MdBom();
        legacyBom.setBomCode("TB-N-" + tag);
        legacyBom.setBomName("空状态新BOM");
        legacyBom.setProductMatId(product.getId());
        legacyBom.setVersion("B");
        legacyBom.setStatus(null);
        bomMapper.insert(legacyBom);
        bomMapper.update(null, new UpdateWrapper<MdBom>()
                .eq("id", legacyBom.getId()).set("status", null));
        MdBomItem item = new MdBomItem();
        item.setBomId(enabledBom.getId());
        item.setMatId(raw.getId());
        item.setMatCode(raw.getMatCode());
        item.setMatName(raw.getMatName());
        item.setQtyPer(BigDecimal.ONE);
        item.setScrapRate(BigDecimal.ZERO);
        item.setItemType("毛坯");
        bomItemMapper.insert(item);

        ProdOrder bomOrder = new ProdOrder();
        bomOrder.setOrderNo("T-BOM-" + tag);
        bomOrder.setProductMatId(product.getId());
        bomOrder.setPlanQty(BigDecimal.ONE);
        bomOrder.setStatus("PENDING");
        orderMapper.insert(bomOrder);
        Map<String, Object> kit = productionService.kitCheck(bomOrder.getId());
        assertEquals(Boolean.TRUE, kit.get("hasBom"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) kit.get("items");
        assertEquals(1, items.size(), "齐套检查应命中明确启用的 BOM");

        // 未结束的新停机默认是处理中，首次关闭不能 409
        MdMachine machine = machineMapper.selectList(null).get(0);
        ProdStopRecord stop = new ProdStopRecord();
        stop.setMachineId(machine.getId());
        stop.setMachineCode(machine.getMacCode());
        stop.setStopType("非计划停机");
        stop.setReasonCode("TOOL_CHANGE");
        stop.setStartTime(LocalDateTime.now().minusMinutes(10));
        stop.setStatus(null);
        productionService.saveStop(stop);
        assertNotEquals("已关闭", stop.getStatus());
        assertNull(stop.getEndTime());
        stopController.close(stop.getId(), null);
        ProdStopRecord closed = stopMapper.selectById(stop.getId());
        assertNotNull(closed.getEndTime());
        assertEquals("已关闭", closed.getStatus());
    }

    @Autowired ProdStopRecordMapper stopMapper;

    // ------------------------------------------------------------------
    // 系统管理：角色改名后迁移账号
    // ------------------------------------------------------------------
    @Test
    @Transactional
    void roleRenameMigratesUsersAndRefreshesPermCache() {
        String tag = String.valueOf(System.nanoTime());
        String oldCode = "T_ROLE_A_" + tag;
        String newCode = "T_ROLE_B_" + tag;
        try {
            SysRole role = new SysRole();
            role.setRoleCode(oldCode);
            role.setRoleName("测试角色");
            role.setPerms("order");
            role.setStatus(1);
            role = systemController.saveRole(role).getData();

            SysUser user = new SysUser();
            user.setUsername("tuser_" + tag);
            user.setPassword("Passw0rd!");
            user.setRealName("测试用户");
            user.setRoleCode(oldCode);
            user.setStatus(1);
            user = systemController.saveUser(user).getData();

            role.setRoleCode(newCode);
            role.setPerms("order,schedule");
            systemController.saveRole(role);

            SysUser reloaded = userMapper.selectById(user.getId());
            assertEquals(newCode, reloaded.getRoleCode(), "角色改名后引用旧编码的账号应迁移到新编码");
            assertNull(PermRegistry.perms(oldCode));
            assertEquals("order,schedule", PermRegistry.perms(newCode));
        } finally {
            PermRegistry.remove(oldCode);
            PermRegistry.remove(newCode);
        }
    }

    // ------------------------------------------------------------------
    // 刀具：卸刀清空机台绑定后才允许刃磨
    // ------------------------------------------------------------------
    @Test
    @Transactional
    void unmountClearsMachineBindingSoGrindIsAllowed() {
        MdMachine machine = machineMapper.selectList(null).get(0);
        ToolLedger tool = new ToolLedger();
        tool.setToolName("测试立铣刀");
        tool.setToolType("立铣刀");
        tool.setSpec("Φ10");
        tool.setStdLifeMin(new BigDecimal("100"));
        tool.setStatus("在库");
        tool = toolController.save(tool).getData();

        Map<String, Object> mount = new HashMap<>();
        mount.put("toolId", tool.getId());
        mount.put("machineId", machine.getId());
        mount.put("offsetNo", "01");
        toolController.mount(mount);

        Map<String, Object> unmount = new HashMap<>();
        unmount.put("toolId", tool.getId());
        unmount.put("useMinutes", 40);
        unmount.put("partQty", 8);
        toolController.unmount(unmount);

        ToolLedger afterUnmount = toolMapper.selectById(tool.getId());
        assertNull(afterUnmount.getMachineId(), "卸刀必须真正清空数据库中的机台绑定");
        assertNull(afterUnmount.getMachineCode());
        assertEquals("在库", afterUnmount.getStatus());

        Map<String, Object> grind = new HashMap<>();
        grind.put("toolId", tool.getId());
        grind.put("grindAmount", "0.2");
        toolController.grind(grind);

        ToolLedger afterGrind = toolMapper.selectById(tool.getId());
        assertEquals("在库", afterGrind.getStatus());
        assertEquals(0, afterGrind.getUsedLifeMin().compareTo(BigDecimal.ZERO));
        assertNull(afterGrind.getMachineId());
    }

    // ------------------------------------------------------------------
    // 上轮阻断：排产后可派工；终检报满自动建检验单并放行
    // ------------------------------------------------------------------
    @Test
    @Transactional
    void scheduleThenDispatchAndFinalInspectionReleaseFlow() {
        MdRouting routing = routingMapper.selectList(null).get(0);
        MdMachine machine = machineMapper.selectList(null).get(0);

        ProdOrder order = new ProdOrder();
        order.setProductMatId(routing.getProductMatId());
        order.setRoutingId(routing.getId());
        order.setPlanQty(BigDecimal.TEN);
        order.setPlanStart(LocalDateTime.now().plusHours(1));
        order.setPlanEnd(LocalDateTime.now().plusDays(2));
        order.setPriority("中");
        ProdOrder saved = orderController.save(order).getData();
        productionService.releaseOrder(saved.getId());
        Map<String, Object> scheduled = productionService.autoSchedule(LocalDateTime.now().plusMinutes(30), List.of(saved.getId()));
        assertTrue(((Number) scheduled.get("scheduled")).intValue() >= 1, "自动排产应至少安排一道工序");
        ProdOrderStep scheduledStep = stepMapper.selectList(new QueryWrapper<ProdOrderStep>()
                        .eq("order_id", saved.getId()).orderByAsc("seq_no")).stream()
                .filter(x -> "DISPATCHED".equals(x.getStatus()) && x.getMachineId() != null)
                .findFirst().orElse(null);
        assertNotNull(scheduledStep, "排产结果中应有已分配机台的工序");
        ProdDispatch dispatch = productionService.createDispatch(scheduledStep.getId(),
                scheduledStep.getMachineId(), null, null, scheduledStep.getPlanQty());
        assertEquals("DISPATCHED", dispatch.getStatus(), "排产后的工序必须可以派工，不能返回 409");

        // 终检工序报满 → 自动建终检单 → 录入实测值判定合格 → 工序与工单完工
        String tag = String.valueOf(System.nanoTime());
        ProdOrder inspOrder = new ProdOrder();
        inspOrder.setOrderNo("T-INSP-" + tag);
        inspOrder.setPlanQty(new BigDecimal("5"));
        inspOrder.setFinishedQty(BigDecimal.ZERO);
        inspOrder.setQualifiedQty(BigDecimal.ZERO);
        inspOrder.setDefectQty(BigDecimal.ZERO);
        inspOrder.setStatus("IN_PROGRESS");
        inspOrder.setProductName("终检测试件");
        orderMapper.insert(inspOrder);

        ProdOrderStep step = new ProdOrderStep();
        step.setOrderId(inspOrder.getId());
        step.setOrderNo(inspOrder.getOrderNo());
        step.setSeqNo(1);
        step.setProcName("终检");
        step.setMachineId(machine.getId());
        step.setMachineCode(machine.getMacCode());
        step.setPlanQty(new BigDecimal("5"));
        step.setFinishedQty(BigDecimal.ZERO);
        step.setQualifiedQty(BigDecimal.ZERO);
        step.setDefectQty(BigDecimal.ZERO);
        step.setRunMinutes(BigDecimal.ZERO);
        step.setStopMinutes(BigDecimal.ZERO);
        step.setIsInspection(1);
        step.setStatus("DISPATCHED");
        stepMapper.insert(step);

        ProdDispatch d = new ProdDispatch();
        d.setDispatchNo("T-INSP-DP-" + tag);
        d.setOrderId(inspOrder.getId());
        d.setOrderNo(inspOrder.getOrderNo());
        d.setStepId(step.getId());
        d.setSeqNo(1);
        d.setProcName("终检");
        d.setMachineId(machine.getId());
        d.setMachineCode(machine.getMacCode());
        d.setPlanQty(new BigDecimal("5"));
        d.setDispatchTime(LocalDateTime.now());
        d.setStatus("DISPATCHED");
        dispatchMapper.insert(d);

        productionService.startWork(d.getId(), null);
        productionService.reportWork(new ProductionService.ReportRequest(
                d.getId(), new BigDecimal("5"), BigDecimal.ZERO, 10.0, 0.0,
                null, null, null, null, null, null, null, null, null), false);

        ProdOrderStep afterReport = stepMapper.selectById(step.getId());
        assertEquals("INSPECTING", afterReport.getStatus());
        assertEquals("FINISHED", dispatchMapper.selectById(d.getId()).getStatus());
        QcInspection inspection = qcInspectionMapper.selectOne(new QueryWrapper<QcInspection>()
                .eq("step_id", step.getId()).eq("insp_type", "FINAL").last("limit 1"));
        assertNotNull(inspection, "终检工序报满后必须自动生成终检单");
        assertEquals("PENDING", inspection.getResult());
        List<QcInspectionItem> items = qcInspectionItemMapper.selectList(new QueryWrapper<QcInspectionItem>()
                .eq("inspection_id", inspection.getId()));
        assertFalse(items.isEmpty(), "自动生成的终检单应带默认检验项");
        for (QcInspectionItem it : items) {
            it.setMeasureValue(it.getNominalValue());
            qualityController.saveItem(it);
        }
        qualityController.judge(inspection.getId(), null);
        assertEquals("FINISHED", stepMapper.selectById(step.getId()).getStatus());
        assertEquals("FINISHED", orderMapper.selectById(inspOrder.getId()).getStatus());
    }

    // ------------------------------------------------------------------
    // 同一工单跨机台并发完工：订单汇总必须被串行化
    // ------------------------------------------------------------------
    @Test
    void concurrentFinishDifferentStepsRollsUpOrder() throws Exception {
        List<Long> cleanupOrderIds = new ArrayList<>();
        List<Long> cleanupStepIds = new ArrayList<>();
        List<Long> cleanupDispatchIds = new ArrayList<>();
        List<String> cleanupOrderNos = new ArrayList<>();
        MdMachine m1 = machineMapper.selectById(1L);
        MdMachine m2 = machineMapper.selectById(2L);
        String originalRun1 = m1.getRunState();
        String originalStatus1 = m1.getStatus();
        String originalRun2 = m2.getRunState();
        String originalStatus2 = m2.getStatus();
        try {
            for (int round = 0; round < 8; round++) {
                String tag = "T-ROLL-" + System.nanoTime() + "-" + round;
                ProdOrder order = new ProdOrder();
                order.setOrderNo(tag);
                cleanupOrderNos.add(tag);
                order.setPlanQty(new BigDecimal("5"));
                order.setFinishedQty(BigDecimal.ZERO);
                order.setQualifiedQty(BigDecimal.ZERO);
                order.setDefectQty(BigDecimal.ZERO);
                order.setStatus("IN_PROGRESS");
                orderMapper.insert(order);
                cleanupOrderIds.add(order.getId());

                List<Long> dispatchIds = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    MdMachine machine = i == 0 ? m1 : m2;
                    ProdOrderStep step = new ProdOrderStep();
                    step.setOrderId(order.getId());
                    step.setOrderNo(tag);
                    step.setSeqNo(i + 1);
                    step.setProcName(i == 0 ? "粗车" : "精车");
                    step.setMachineId(machine.getId());
                    step.setMachineCode(machine.getMacCode());
                    step.setPlanQty(new BigDecimal("5"));
                    step.setFinishedQty(BigDecimal.ZERO);
                    step.setQualifiedQty(BigDecimal.ZERO);
                    step.setDefectQty(BigDecimal.ZERO);
                    step.setRunMinutes(BigDecimal.ZERO);
                    step.setStopMinutes(BigDecimal.ZERO);
                    step.setIsInspection(0);
                    step.setStatus("DISPATCHED");
                    stepMapper.insert(step);
                    cleanupStepIds.add(step.getId());

                    ProdDispatch d = new ProdDispatch();
                    d.setDispatchNo(tag + "-DP-" + i);
                    d.setOrderId(order.getId());
                    d.setOrderNo(tag);
                    d.setStepId(step.getId());
                    d.setSeqNo(i + 1);
                    d.setProcName(step.getProcName());
                    d.setMachineId(machine.getId());
                    d.setMachineCode(machine.getMacCode());
                    d.setPlanQty(new BigDecimal("5"));
                    d.setDispatchTime(LocalDateTime.now());
                    d.setStatus("DISPATCHED");
                    dispatchMapper.insert(d);
                    cleanupDispatchIds.add(d.getId());
                    dispatchIds.add(d.getId());
                }

                ExecutorService pool = Executors.newFixedThreadPool(2);
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch go = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(2);
                List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
                for (Long dispatchId : dispatchIds) {
                    pool.submit(() -> {
                        ready.countDown();
                        try {
                            go.await();
                            productionService.reportWork(new ProductionService.ReportRequest(
                                    dispatchId, new BigDecimal("5"), BigDecimal.ZERO, 5.0, 0.0,
                                    null, null, null, null, null, null, null, null, null), false);
                        } catch (Throwable t) {
                            errors.add(t);
                        } finally {
                            done.countDown();
                        }
                    });
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                go.countDown();
                assertTrue(done.await(20, TimeUnit.SECONDS));
                pool.shutdownNow();
                assertTrue(errors.isEmpty(), "并发报工不应失败：" + errors);

                List<ProdOrderStep> steps = stepMapper.selectList(new QueryWrapper<ProdOrderStep>()
                        .eq("order_id", order.getId()));
                assertTrue(steps.stream().allMatch(x -> "FINISHED".equals(x.getStatus())),
                        "第 " + round + " 轮两道工序都应完工：" + steps.stream().map(ProdOrderStep::getStatus).toList());
                ProdOrder reloaded = orderMapper.selectById(order.getId());
                assertEquals("FINISHED", reloaded.getStatus(), "第 " + round + " 轮工单应汇总为已完工");
                assertEquals(0, reloaded.getFinishedQty().compareTo(new BigDecimal("5")),
                        "第 " + round + " 轮工单完工量应为末道工序数量");
            }
        } finally {
            for (Long id : cleanupDispatchIds) reportMapper.delete(new QueryWrapper<ProdTaskReport>().eq("dispatch_id", id));
            if (!cleanupOrderNos.isEmpty()) {
                statusLogMapper.delete(new QueryWrapper<ProdMachineStatusLog>().in("order_no", cleanupOrderNos));
            }
            for (Long id : cleanupDispatchIds) dispatchMapper.deleteById(id);
            for (Long id : cleanupStepIds) stepMapper.deleteById(id);
            for (Long id : cleanupOrderIds) orderMapper.deleteById(id);
            MdMachine r1 = machineMapper.selectById(m1.getId());
            if (r1 != null) { r1.setRunState(originalRun1); r1.setStatus(originalStatus1); machineMapper.updateById(r1); }
            MdMachine r2 = machineMapper.selectById(m2.getId());
            if (r2 != null) { r2.setRunState(originalRun2); r2.setStatus(originalStatus2); machineMapper.updateById(r2); }
        }
    }

    // ------------------------------------------------------------------
    // 首件 PASS 不能跳过终检；提前完工终检通过后必须可继续补报
    // ------------------------------------------------------------------
    @Test
    @Transactional
    void firstPassCannotSkipFinalInspectionAndEarlyFinishCanResume() {
        MdMachine machine = machineMapper.selectById(1L);
        MdRouting routing = routingMapper.selectById(1L);

        // --- 场景 1：终检单待判定时，另一张首件单 PASS 不能放行工序 ---
        String tag1 = "T-FIRST-" + System.nanoTime();
        ProdOrder order1 = new ProdOrder();
        order1.setOrderNo(tag1);
        order1.setPlanQty(new BigDecimal("5"));
        order1.setFinishedQty(BigDecimal.ZERO);
        order1.setQualifiedQty(BigDecimal.ZERO);
        order1.setDefectQty(BigDecimal.ZERO);
        order1.setStatus("IN_PROGRESS");
        order1.setProductName("首件跳过终检测试");
        orderMapper.insert(order1);
        ProdOrderStep step1 = newInspectionStep(order1, machine, "DISPATCHED");
        ProdDispatch d1 = newDispatch(order1, step1, machine, tag1 + "-DP");
        productionService.startWork(d1.getId(), null);
        productionService.reportWork(new ProductionService.ReportRequest(
                d1.getId(), new BigDecimal("5"), BigDecimal.ZERO, 5.0, 0.0,
                null, null, null, null, null, null, null, null, null), false);
        QcInspection finalIns1 = latestFinalInspection(step1.getId());
        assertNotNull(finalIns1);
        QcInspection firstIns = qualityController.firstArticle(step1.getId(), null).getData();
        fillAndPassItems(firstIns.getId());
        qualityController.judge(firstIns.getId(), null);

        assertEquals("INSPECTING", stepMapper.selectById(step1.getId()).getStatus(),
                "首件 PASS 不能替代终检放行工序");
        assertEquals("PENDING", qcInspectionMapper.selectById(finalIns1.getId()).getResult());
        assertEquals("IN_PROGRESS", orderMapper.selectById(order1.getId()).getStatus());

        fillAndPassItems(finalIns1.getId());
        qualityController.judge(finalIns1.getId(), null);
        assertEquals("FINISHED", stepMapper.selectById(step1.getId()).getStatus());
        assertEquals("FINISHED", orderMapper.selectById(order1.getId()).getStatus());

        // --- 场景 2：计划 5 件只报 2 件点完工，终检 PASS 后应回到 RUNNING 且派工单重开，可继续补报 ---
        String tag2 = "T-EARLY-" + System.nanoTime();
        ProdOrder order2 = new ProdOrder();
        order2.setOrderNo(tag2);
        order2.setPlanQty(new BigDecimal("5"));
        order2.setFinishedQty(BigDecimal.ZERO);
        order2.setQualifiedQty(BigDecimal.ZERO);
        order2.setDefectQty(BigDecimal.ZERO);
        order2.setStatus("IN_PROGRESS");
        order2.setProductName("提前完工补报测试");
        orderMapper.insert(order2);
        ProdOrderStep step2 = newInspectionStep(order2, machine, "DISPATCHED");
        ProdDispatch d2 = newDispatch(order2, step2, machine, tag2 + "-DP");
        productionService.startWork(d2.getId(), null);
        productionService.reportWork(new ProductionService.ReportRequest(
                d2.getId(), new BigDecimal("2"), BigDecimal.ZERO, 5.0, 0.0,
                null, null, null, null, null, null, null, null, null), true);
        assertEquals("INSPECTING", stepMapper.selectById(step2.getId()).getStatus());
        assertEquals("FINISHED", dispatchMapper.selectById(d2.getId()).getStatus());
        QcInspection finalIns2 = latestFinalInspection(step2.getId());
        assertNotNull(finalIns2);
        fillAndPassItems(finalIns2.getId());
        qualityController.judge(finalIns2.getId(), null);

        assertEquals("RUNNING", stepMapper.selectById(step2.getId()).getStatus(),
                "未报满的检验工序终检合格后应回到 RUNNING");
        assertEquals("RECEIVED", dispatchMapper.selectById(d2.getId()).getStatus(),
                "派工单必须重开为 RECEIVED，否则补报会被 409 拦截");

        productionService.reportWork(new ProductionService.ReportRequest(
                d2.getId(), new BigDecimal("3"), BigDecimal.ZERO, 5.0, 0.0,
                null, null, null, null, null, null, null, null, null), false);
        assertEquals("INSPECTING", stepMapper.selectById(step2.getId()).getStatus());
        assertEquals(0, stepMapper.selectById(step2.getId()).getFinishedQty().compareTo(new BigDecimal("5")));
        QcInspection finalIns2b = latestFinalInspection(step2.getId());
        assertNotNull(finalIns2b);
        assertNotEquals(finalIns2.getId(), finalIns2b.getId());
        fillAndPassItems(finalIns2b.getId());
        qualityController.judge(finalIns2b.getId(), null);
        assertEquals("FINISHED", stepMapper.selectById(step2.getId()).getStatus());
        assertEquals("FINISHED", orderMapper.selectById(order2.getId()).getStatus());
    }

    private ProdOrderStep newInspectionStep(ProdOrder order, MdMachine machine, String status) {
        ProdOrderStep step = new ProdOrderStep();
        step.setOrderId(order.getId());
        step.setOrderNo(order.getOrderNo());
        step.setSeqNo(1);
        step.setProcName("终检");
        step.setMachineId(machine.getId());
        step.setMachineCode(machine.getMacCode());
        step.setPlanQty(order.getPlanQty());
        step.setFinishedQty(BigDecimal.ZERO);
        step.setQualifiedQty(BigDecimal.ZERO);
        step.setDefectQty(BigDecimal.ZERO);
        step.setRunMinutes(BigDecimal.ZERO);
        step.setStopMinutes(BigDecimal.ZERO);
        step.setIsInspection(1);
        step.setStatus(status);
        stepMapper.insert(step);
        return step;
    }

    private ProdDispatch newDispatch(ProdOrder order, ProdOrderStep step, MdMachine machine, String no) {
        ProdDispatch d = new ProdDispatch();
        d.setDispatchNo(no);
        d.setOrderId(order.getId());
        d.setOrderNo(order.getOrderNo());
        d.setStepId(step.getId());
        d.setSeqNo(step.getSeqNo());
        d.setProcName(step.getProcName());
        d.setMachineId(machine.getId());
        d.setMachineCode(machine.getMacCode());
        d.setPlanQty(step.getPlanQty());
        d.setDispatchTime(LocalDateTime.now());
        d.setStatus("DISPATCHED");
        dispatchMapper.insert(d);
        return d;
    }

    private QcInspection latestFinalInspection(Long stepId) {
        return qcInspectionMapper.selectOne(new QueryWrapper<QcInspection>()
                .eq("step_id", stepId).eq("insp_type", "FINAL").orderByDesc("id").last("limit 1"));
    }

    private void fillAndPassItems(Long inspectionId) {
        List<QcInspectionItem> items = qcInspectionItemMapper.selectList(new QueryWrapper<QcInspectionItem>()
                .eq("inspection_id", inspectionId));
        assertFalse(items.isEmpty());
        for (QcInspectionItem it : items) {
            it.setMeasureValue(it.getNominalValue());
            qualityController.saveItem(it);
        }
    }

    // ------------------------------------------------------------------
    // 下达接口必须遵守工单状态机
    // ------------------------------------------------------------------
    @Test
    @Transactional
    void releaseRejectsCanceledAndHoldOrders() {
        MdRouting routing = routingMapper.selectById(1L);
        ProdOrder canceled = new ProdOrder();
        canceled.setOrderNo("T-REL-C-" + System.nanoTime());
        canceled.setProductMatId(routing.getProductMatId());
        canceled.setRoutingId(routing.getId());
        canceled.setPlanQty(BigDecimal.ONE);
        canceled.setStatus("CANCELED");
        orderMapper.insert(canceled);
        assertThrows(BizException.class, () -> productionService.releaseOrder(canceled.getId()));
        assertEquals("CANCELED", orderMapper.selectById(canceled.getId()).getStatus());
        assertEquals(0L, stepMapper.selectCount(new QueryWrapper<ProdOrderStep>().eq("order_id", canceled.getId())));

        ProdOrder hold = new ProdOrder();
        hold.setOrderNo("T-REL-H-" + System.nanoTime());
        hold.setProductMatId(routing.getProductMatId());
        hold.setRoutingId(routing.getId());
        hold.setPlanQty(BigDecimal.ONE);
        hold.setStatus("HOLD");
        orderMapper.insert(hold);
        assertThrows(BizException.class, () -> productionService.releaseOrder(hold.getId()));
        assertEquals("HOLD", orderMapper.selectById(hold.getId()).getStatus());
        assertEquals(0L, stepMapper.selectCount(new QueryWrapper<ProdOrderStep>().eq("order_id", hold.getId())));
    }

    // ------------------------------------------------------------------
    // 批量派工不能被已有 100 条已派工任务堵住
    // ------------------------------------------------------------------
    @Test
    @Transactional
    void batchDispatchIsNotBlockedByAlreadyDispatchedSteps() {
        MdRouting routing = routingMapper.selectById(1L);
        ProdOrder order = new ProdOrder();
        order.setOrderNo("T-BATCH-" + System.nanoTime());
        order.setProductMatId(routing.getProductMatId());
        order.setRoutingId(routing.getId());
        order.setPlanQty(BigDecimal.ONE);
        order.setStatus("PENDING");
        orderMapper.insert(order);

        LocalDateTime base = LocalDateTime.now().minusDays(1);
        for (int i = 0; i < 100; i++) {
            ProdOrderStep s = new ProdOrderStep();
            s.setOrderId(order.getId());
            s.setOrderNo(order.getOrderNo());
            s.setSeqNo(i + 1);
            s.setProcName("已派工序" + i);
            s.setPlanQty(BigDecimal.ONE);
            s.setPlanStart(base.plusSeconds(i));
            s.setStatus("DISPATCHED");
            stepMapper.insert(s);
            ProdDispatch d = new ProdDispatch();
            d.setDispatchNo(order.getOrderNo() + "-OLD-" + i);
            d.setOrderId(order.getId());
            d.setOrderNo(order.getOrderNo());
            d.setStepId(s.getId());
            d.setProcName(s.getProcName());
            d.setPlanQty(BigDecimal.ONE);
            d.setStatus("DISPATCHED");
            dispatchMapper.insert(d);
        }
        ProdOrderStep fresh = new ProdOrderStep();
        fresh.setOrderId(order.getId());
        fresh.setOrderNo(order.getOrderNo());
        fresh.setSeqNo(101);
        fresh.setProcName("新待派工序");
        fresh.setPlanQty(BigDecimal.ONE);
        fresh.setPlanStart(LocalDateTime.now().plusHours(2));
        fresh.setStatus("PENDING");
        stepMapper.insert(fresh);

        Map<String, Object> res = dispatchController.batch(new HashMap<>()).getData();
        assertEquals(1, ((Number) res.get("total")).intValue(), "批量派工应找到新的待派工序");
        assertEquals(1, ((Number) res.get("dispatched")).intValue());
        assertEquals("DISPATCHED", stepMapper.selectById(fresh.getId()).getStatus());
        Long dispatchCount = dispatchMapper.selectCount(new QueryWrapper<ProdDispatch>()
                .eq("step_id", fresh.getId()));
        assertEquals(1L, dispatchCount);
    }

    // ------------------------------------------------------------------
    // 设备侧并发：同一故障只关闭一次，同一计划只生成一张保养工单
    // ------------------------------------------------------------------
    @Test
    void equipmentConcurrentCloseAndGenerateAreIdempotent() throws Exception {
        MdMachine machine = machineMapper.selectById(1L);
        String tag = String.valueOf(System.nanoTime());
        EqMaintPlan plan = new EqMaintPlan();
        plan.setPlanCode("T-MP-" + tag);
        plan.setPlanName("并发保养计划");
        plan.setMachineId(machine.getId());
        plan.setMachineCode(machine.getMacCode());
        plan.setMaintType("定期保养");
        plan.setPeriodType("月");
        plan.setPeriodValue(1);
        plan.setNextDate(LocalDate.now());
        plan.setPrincipal("测试");
        plan.setContent("测试");
        plan.setStatus("正常");
        maintPlanMapper.insert(plan);

        EqFault fault = new EqFault();
        fault.setFaultNo("T-FT-" + tag);
        fault.setMachineId(machine.getId());
        fault.setMachineCode(machine.getMacCode());
        fault.setFaultType("机械");
        fault.setFaultDesc("并发关闭测试故障");
        fault.setReportTime(LocalDateTime.now().minusHours(1));
        fault.setStatus("待维修");
        faultMapper.insert(fault);

        try {
            ExecutorService pool = Executors.newFixedThreadPool(4);
            CountDownLatch ready = new CountDownLatch(4);
            CountDownLatch go = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(4);
            AtomicInteger planOk = new AtomicInteger();
            AtomicInteger planConflict = new AtomicInteger();
            AtomicInteger faultOk = new AtomicInteger();
            AtomicInteger faultConflict = new AtomicInteger();
            for (int i = 0; i < 4; i++) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        try {
                            equipmentController.generateMaintOrder(plan.getId());
                            planOk.incrementAndGet();
                        } catch (BizException e) {
                            planConflict.incrementAndGet();
                        }
                        try {
                            equipmentController.closeFault(fault.getId(), new HashMap<>());
                            faultOk.incrementAndGet();
                        } catch (BizException e) {
                            faultConflict.incrementAndGet();
                        }
                    } catch (Exception ignored) {
                        // 线程等待异常
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            assertTrue(done.await(20, TimeUnit.SECONDS));
            pool.shutdownNow();

            assertEquals(1, planOk.get(), "同一计划并发生成只能成功一次");
            assertEquals(3, planConflict.get());
            assertEquals(1, faultOk.get(), "同一故障并发关闭只能成功一次");
            assertEquals(3, faultConflict.get());
            Long maintCount = maintOrderMapper.selectCount(new QueryWrapper<EqMaintOrder>()
                    .eq("plan_id", plan.getId()));
            assertEquals(1L, maintCount);
            Long stopCount = stopMapper.selectCount(new QueryWrapper<ProdStopRecord>()
                    .like("remark", fault.getFaultNo()));
            assertEquals(1L, stopCount, "一次故障关闭只应生成一条停机记录");
        } finally {
            stopMapper.delete(new QueryWrapper<ProdStopRecord>().like("remark", fault.getFaultNo()));
            maintOrderMapper.delete(new QueryWrapper<EqMaintOrder>().eq("plan_id", plan.getId()));
            faultMapper.deleteById(fault.getId());
            maintPlanMapper.deleteById(plan.getId());
        }
    }

    // ------------------------------------------------------------------
    // 种子路线 1 从下达到终检的完整流程（含自动排产全部分配机台）
    // ------------------------------------------------------------------
    @Test
    @Transactional
    void seedRoutingFullFlowSchedulesEveryStepAndFinishesAtFinalInspection() {
        MdRouting routing = routingMapper.selectById(1L);
        ProdOrder order = new ProdOrder();
        order.setProductMatId(routing.getProductMatId());
        order.setRoutingId(1L);
        order.setPlanQty(new BigDecimal("5"));
        order.setPlanStart(LocalDateTime.now().plusHours(1));
        order.setPlanEnd(LocalDateTime.now().plusDays(3));
        order.setPriority("中");
        ProdOrder saved = orderController.save(order).getData();
        productionService.releaseOrder(saved.getId());
        List<ProdOrderStep> steps = stepMapper.selectList(new QueryWrapper<ProdOrderStep>()
                .eq("order_id", saved.getId()).orderByAsc("seq_no"));
        assertEquals(7, steps.size());

        Map<String, Object> scheduled = productionService.autoSchedule(
                LocalDateTime.now().plusMinutes(30), List.of(saved.getId()));
        assertEquals(7, ((Number) scheduled.get("scheduled")).intValue(), "路线 1 全部 7 道工序都应排产成功");
        assertEquals(0, ((Number) scheduled.get("unassigned")).intValue(), "不应有工序因缺机台而未分配");
        steps = stepMapper.selectList(new QueryWrapper<ProdOrderStep>()
                .eq("order_id", saved.getId()).orderByAsc("seq_no"));
        assertTrue(steps.stream().allMatch(s -> s.getMachineId() != null), "每道工序（含去毛刺与终检）都要有机台");

        for (ProdOrderStep step : steps) {
            ProdDispatch d = productionService.createDispatch(step.getId(), step.getMachineId(),
                    null, null, step.getPlanQty());
            productionService.startWork(d.getId(), step.getNcProgramNo());
            productionService.reportWork(new ProductionService.ReportRequest(
                    d.getId(), step.getPlanQty(), BigDecimal.ZERO, 5.0, 0.0,
                    null, null, null, null, null, null, null, null, null), false);
            ProdOrderStep current = stepMapper.selectById(step.getId());
            if (Integer.valueOf(1).equals(step.getIsInspection())) {
                assertEquals("INSPECTING", current.getStatus());
                QcInspection ins = latestFinalInspection(step.getId());
                assertNotNull(ins, "终检工序报满后必须自动生成终检单");
                fillAndPassItems(ins.getId());
                qualityController.judge(ins.getId(), null);
                current = stepMapper.selectById(step.getId());
            }
            assertEquals("FINISHED", current.getStatus(), "工序 " + step.getProcName() + " 应完工");
        }
        ProdOrder done = orderMapper.selectById(saved.getId());
        assertEquals("FINISHED", done.getStatus());
        assertEquals(0, done.getFinishedQty().compareTo(new BigDecimal("5")));
    }


    // ------------------------------------------------------------------
    // 两张终检单并发判定：都 PASS 时应放行一次；任一 FAIL 时不得放行
    // ------------------------------------------------------------------
    @Test
    void concurrentFinalInspectionsBothPassReleaseStep() throws Exception {
        List<Long> orderIds = new ArrayList<>();
        List<Long> stepIds = new ArrayList<>();
        List<Long> inspIds = new ArrayList<>();
        try {
            for (int round = 0; round < 12; round++) {
                String tag = "T-CFIN-" + System.nanoTime() + "-" + round;
                ProdOrder order = new ProdOrder();
                order.setOrderNo(tag);
                order.setPlanQty(new BigDecimal("5"));
                order.setFinishedQty(BigDecimal.ZERO);
                order.setQualifiedQty(BigDecimal.ZERO);
                order.setDefectQty(BigDecimal.ZERO);
                order.setStatus("IN_PROGRESS");
                orderMapper.insert(order);
                orderIds.add(order.getId());

                ProdOrderStep step = new ProdOrderStep();
                step.setOrderId(order.getId());
                step.setOrderNo(tag);
                step.setSeqNo(1);
                step.setProcName("终检");
                step.setPlanQty(new BigDecimal("5"));
                step.setFinishedQty(new BigDecimal("5"));
                step.setQualifiedQty(new BigDecimal("5"));
                step.setDefectQty(BigDecimal.ZERO);
                step.setIsInspection(1);
                step.setStatus("INSPECTING");
                stepMapper.insert(step);
                stepIds.add(step.getId());

                List<Long> pair = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    QcInspection ins = new QcInspection();
                    ins.setInspNo(tag + "-QC-" + i);
                    ins.setInspType("FINAL");
                    ins.setOrderId(order.getId());
                    ins.setOrderNo(tag);
                    ins.setStepId(step.getId());
                    ins.setProcName("终检");
                    ins.setSampleQty(1);
                    ins.setQualifiedQty(0);
                    ins.setDefectQty(0);
                    ins.setResult("PENDING");
                    ins.setInspTime(LocalDateTime.now());
                    qcInspectionMapper.insert(ins);
                    inspIds.add(ins.getId());
                    QcInspectionItem item = new QcInspectionItem();
                    item.setInspectionId(ins.getId());
                    item.setItemName("外圆直径");
                    item.setItemType("DIM");
                    item.setNominalValue(new BigDecimal("45"));
                    item.setUpperTol(new BigDecimal("0.02"));
                    item.setLowerTol(new BigDecimal("-0.02"));
                    item.setMeasureValue(new BigDecimal("45.00"));
                    item.setResult("PASS");
                    qcInspectionItemMapper.insert(item);
                    pair.add(ins.getId());
                }

                ExecutorService pool = Executors.newFixedThreadPool(2);
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch go = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(2);
                List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
                for (Long insId : pair) {
                    pool.submit(() -> {
                        ready.countDown();
                        try {
                            go.await();
                            qualityController.judge(insId, null);
                        } catch (Throwable t) {
                            errors.add(t);
                        } finally {
                            done.countDown();
                        }
                    });
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                go.countDown();
                assertTrue(done.await(20, TimeUnit.SECONDS));
                pool.shutdownNow();
                assertTrue(errors.isEmpty(), "第 " + round + " 轮并发判定不应报错：" + errors);
                for (Long insId : pair) {
                    assertEquals("PASS", qcInspectionMapper.selectById(insId).getResult());
                }
                assertEquals("FINISHED", stepMapper.selectById(step.getId()).getStatus(),
                        "第 " + round + " 轮两张终检单都 PASS 后工序必须放行");
                assertEquals("FINISHED", orderMapper.selectById(order.getId()).getStatus(),
                        "第 " + round + " 轮工单应完工");
            }
        } finally {
            for (Long insId : inspIds) {
                qcInspectionItemMapper.delete(new QueryWrapper<QcInspectionItem>().eq("inspection_id", insId));
                qcInspectionMapper.deleteById(insId);
            }
            for (Long id : stepIds) stepMapper.deleteById(id);
            for (Long id : orderIds) orderMapper.deleteById(id);
        }
    }

    @Test
    @Transactional
    void finalFailBlocksAnotherFinalPass() {
        MdRouting routing = routingMapper.selectById(1L);
        for (boolean failFirst : new boolean[]{true, false}) {
            String tag = "T-FFAIL-" + System.nanoTime() + "-" + failFirst;
            ProdOrder order = new ProdOrder();
            order.setOrderNo(tag);
            order.setPlanQty(new BigDecimal("5"));
            order.setStatus("IN_PROGRESS");
            order.setProductName("终检互斥测试");
            orderMapper.insert(order);
            ProdOrderStep step = new ProdOrderStep();
            step.setOrderId(order.getId());
            step.setOrderNo(tag);
            step.setSeqNo(1);
            step.setProcName("终检");
            step.setPlanQty(new BigDecimal("5"));
            step.setFinishedQty(new BigDecimal("5"));
            step.setQualifiedQty(new BigDecimal("5"));
            step.setDefectQty(BigDecimal.ZERO);
            step.setIsInspection(1);
            step.setStatus("INSPECTING");
            stepMapper.insert(step);

            Long passId = insertFinalInspection(order, step, tag + "-P", "PASS");
            Long failId = insertFinalInspection(order, step, tag + "-F", "FAIL");
            if (failFirst) {
                qualityController.judge(failId, null);
                qualityController.judge(passId, null);
            } else {
                qualityController.judge(passId, null);
                qualityController.judge(failId, null);
            }
            assertEquals("FAIL", qcInspectionMapper.selectById(failId).getResult());
            assertEquals("PASS", qcInspectionMapper.selectById(passId).getResult());
            assertEquals("INSPECTING", stepMapper.selectById(step.getId()).getStatus(),
                    "同一工序存在 FAIL 终检单时不能因另一张 PASS 而放行");
            assertEquals("IN_PROGRESS", orderMapper.selectById(order.getId()).getStatus());

            // 通用保存/更新不能直接把 FAIL 改成 PASS，再重判另一张 PASS 终检单也不能放行
            QcInspection forgedUpdate = new QcInspection();
            forgedUpdate.setId(failId);
            forgedUpdate.setResult("PASS");
            BizException upErr = assertThrows(BizException.class, () -> qualityController.update(forgedUpdate));
            assertEquals(BizException.BAD_REQUEST, upErr.getCode());
            QcInspection forgedSave = new QcInspection();
            forgedSave.setId(failId);
            forgedSave.setResult("PASS");
            BizException saveErr = assertThrows(BizException.class, () -> qualityController.save(forgedSave));
            assertEquals(BizException.BAD_REQUEST, saveErr.getCode());
            assertEquals("FAIL", qcInspectionMapper.selectById(failId).getResult(),
                    "通用入口被拒绝后检验单结论必须保持 FAIL");

            // 修改检验类型或所属工序同样能绕过终检门禁，也必须拦截
            QcInspection typeTamper = new QcInspection();
            typeTamper.setId(failId);
            typeTamper.setInspType("PATROL");
            assertEquals(BizException.BAD_REQUEST, assertThrows(BizException.class,
                    () -> qualityController.update(typeTamper)).getCode());
            QcInspection stepTamper = new QcInspection();
            stepTamper.setId(failId);
            stepTamper.setStepId(step.getId() + 99999);
            assertEquals(BizException.BAD_REQUEST, assertThrows(BizException.class,
                    () -> qualityController.update(stepTamper)).getCode());
            assertEquals("FINAL", qcInspectionMapper.selectById(failId).getInspType());
            assertEquals(step.getId(), qcInspectionMapper.selectById(failId).getStepId());

            // 仅修改非结论字段仍允许，结论保持不变
            QcInspection edit = new QcInspection();
            edit.setId(failId);
            edit.setRemark("仅改备注");
            qualityController.update(edit);
            QcInspection afterEdit = qcInspectionMapper.selectById(failId);
            assertEquals("FAIL", afterEdit.getResult());
            assertEquals("仅改备注", afterEdit.getRemark());

            qualityController.judge(passId, null);
            assertEquals("INSPECTING", stepMapper.selectById(step.getId()).getStatus(),
                    "FAIL 终检单仍存在时，再次判定另一张 PASS 终检单也不能放行");
            assertEquals("IN_PROGRESS", orderMapper.selectById(order.getId()).getStatus());
        }

        // 通用新增同样不能伪造 PASS 终检单参与放行判断
        QcInspection forgedNew = new QcInspection();
        forgedNew.setInspNo("T-FORGED-" + System.nanoTime());
        forgedNew.setInspType("FINAL");
        forgedNew.setSampleQty(1);
        forgedNew.setResult("PASS");
        BizException createErr = assertThrows(BizException.class, () -> qualityController.save(forgedNew));
        assertEquals(BizException.BAD_REQUEST, createErr.getCode());
    }

    private Long insertFinalInspection(ProdOrder order, ProdOrderStep step, String no, String itemResult) {
        QcInspection ins = new QcInspection();
        ins.setInspNo(no);
        ins.setInspType("FINAL");
        ins.setOrderId(order.getId());
        ins.setOrderNo(order.getOrderNo());
        ins.setStepId(step.getId());
        ins.setProcName("终检");
        ins.setSampleQty(1);
        ins.setResult("PENDING");
        ins.setInspTime(LocalDateTime.now());
        qcInspectionMapper.insert(ins);
        QcInspectionItem item = new QcInspectionItem();
        item.setInspectionId(ins.getId());
        item.setItemName("外圆直径");
        item.setItemType("DIM");
        item.setNominalValue(new BigDecimal("45"));
        item.setUpperTol(new BigDecimal("0.02"));
        item.setLowerTol(new BigDecimal("-0.02"));
        item.setMeasureValue("FAIL".equals(itemResult) ? new BigDecimal("45.50") : new BigDecimal("45.00"));
        item.setResult(itemResult);
        qcInspectionItemMapper.insert(item);
        return ins.getId();
    }

    // ------------------------------------------------------------------
    // 取消工单与开工并发：锁顺序一致（工单 → 派工单 → 机台），不能死锁
    // ------------------------------------------------------------------
    @Test
    void cancelAndStartConcurrentDoNotDeadlock() throws Exception {
        MdMachine machine = machineMapper.selectById(1L);
        String originalRunState = machine.getRunState();
        String originalStatus = machine.getStatus();
        List<Long> orderIds = new ArrayList<>();
        List<Long> stepIds = new ArrayList<>();
        List<Long> dispatchIds = new ArrayList<>();
        List<String> orderNos = new ArrayList<>();
        try {
            for (int round = 0; round < 20; round++) {
                String tag = "T-CANCEL-" + System.nanoTime() + "-" + round;
                ProdOrder order = new ProdOrder();
                order.setOrderNo(tag);
                orderNos.add(tag);
                order.setPlanQty(new BigDecimal("5"));
                order.setFinishedQty(BigDecimal.ZERO);
                order.setQualifiedQty(BigDecimal.ZERO);
                order.setDefectQty(BigDecimal.ZERO);
                order.setStatus("IN_PROGRESS");
                orderMapper.insert(order);
                orderIds.add(order.getId());

                ProdOrderStep step = new ProdOrderStep();
                step.setOrderId(order.getId());
                step.setOrderNo(tag);
                step.setSeqNo(1);
                step.setProcName("车削");
                step.setMachineId(machine.getId());
                step.setMachineCode(machine.getMacCode());
                step.setPlanQty(new BigDecimal("5"));
                step.setFinishedQty(BigDecimal.ZERO);
                step.setQualifiedQty(BigDecimal.ZERO);
                step.setDefectQty(BigDecimal.ZERO);
                step.setIsInspection(0);
                step.setStatus("DISPATCHED");
                stepMapper.insert(step);
                stepIds.add(step.getId());

                ProdDispatch d = new ProdDispatch();
                d.setDispatchNo(tag + "-DP");
                d.setOrderId(order.getId());
                d.setOrderNo(tag);
                d.setStepId(step.getId());
                d.setSeqNo(1);
                d.setProcName("车削");
                d.setMachineId(machine.getId());
                d.setMachineCode(machine.getMacCode());
                d.setPlanQty(new BigDecimal("5"));
                d.setDispatchTime(LocalDateTime.now());
                d.setStatus("DISPATCHED");
                dispatchMapper.insert(d);
                dispatchIds.add(d.getId());

                ExecutorService pool = Executors.newFixedThreadPool(2);
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch go = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(2);
                AtomicInteger startOk = new AtomicInteger();
                AtomicInteger cancelOk = new AtomicInteger();
                List<Throwable> unexpected = Collections.synchronizedList(new ArrayList<>());
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        productionService.startWork(d.getId(), null);
                        startOk.incrementAndGet();
                    } catch (BizException e) {
                        // 被取消拦截，属于正常结果
                    } catch (Throwable t) {
                        unexpected.add(t);
                    } finally {
                        done.countDown();
                    }
                });
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        orderController.changeStatus(order.getId(), "CANCELED");
                        cancelOk.incrementAndGet();
                    } catch (BizException e) {
                        // 开工成功后取消被 409 拦截，属于正常结果
                    } catch (Throwable t) {
                        unexpected.add(t);
                    } finally {
                        done.countDown();
                    }
                });
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                go.countDown();
                assertTrue(done.await(20, TimeUnit.SECONDS));
                pool.shutdownNow();
                assertTrue(unexpected.isEmpty(), "第 " + round + " 轮出现死锁或非业务异常：" + unexpected);
                assertEquals(1, startOk.get() + cancelOk.get(),
                        "第 " + round + " 轮开工与取消只能有一个成功");

                ProdOrder afterOrder = orderMapper.selectById(order.getId());
                ProdOrderStep afterStep = stepMapper.selectById(step.getId());
                ProdDispatch afterDispatch = dispatchMapper.selectById(d.getId());
                if (startOk.get() == 1) {
                    assertEquals("IN_PROGRESS", afterOrder.getStatus());
                    assertEquals("RUNNING", afterStep.getStatus());
                    assertEquals("RUNNING", afterDispatch.getStatus());
                } else {
                    assertEquals("CANCELED", afterOrder.getStatus());
                    assertEquals("CANCELED", afterStep.getStatus());
                    assertEquals("CANCELED", afterDispatch.getStatus());
                }

                // 清理本轮数据，避免影响下一轮
                reportMapper.delete(new QueryWrapper<ProdTaskReport>().eq("dispatch_id", d.getId()));
                statusLogMapper.delete(new QueryWrapper<ProdMachineStatusLog>().eq("order_no", tag));
                dispatchMapper.deleteById(d.getId());
                stepMapper.deleteById(step.getId());
                orderMapper.deleteById(order.getId());
                dispatchIds.remove(d.getId());
                stepIds.remove(step.getId());
                orderIds.remove(order.getId());
                orderNos.remove(tag);
            }
        } finally {
            if (!dispatchIds.isEmpty()) {
                reportMapper.delete(new QueryWrapper<ProdTaskReport>().in("dispatch_id", dispatchIds));
            }
            if (!orderNos.isEmpty()) {
                statusLogMapper.delete(new QueryWrapper<ProdMachineStatusLog>().in("order_no", orderNos));
            }
            for (Long id : dispatchIds) dispatchMapper.deleteById(id);
            for (Long id : stepIds) stepMapper.deleteById(id);
            for (Long id : orderIds) orderMapper.deleteById(id);
            MdMachine restore = machineMapper.selectById(machine.getId());
            if (restore != null) {
                restore.setRunState(originalRunState);
                restore.setStatus(originalStatus);
                machineMapper.updateById(restore);
            }
        }
    }

    // ------------------------------------------------------------------
    // 老库升级：主数据初始化被跳过后，增量脚本必须补齐新增机台且幂等
    // ------------------------------------------------------------------
    @Test
    void upgradeScriptRestoresNewMachinesOnExistingDatabase() throws Exception {
        machineMapper.delete(new QueryWrapper<MdMachine>().in("mac_code", List.of("MC-013", "MC-014")));
        assertEquals(0L, machineMapper.selectCount(new QueryWrapper<MdMachine>().in("mac_code", List.of("MC-013", "MC-014"))));
        sqlBootstrap.run(null);
        assertEquals(1L, machineMapper.selectCount(new QueryWrapper<MdMachine>().eq("mac_code", "MC-013")));
        assertEquals(1L, machineMapper.selectCount(new QueryWrapper<MdMachine>().eq("mac_code", "MC-014")));
        // 再次执行不能产生重复机台
        sqlBootstrap.run(null);
        assertEquals(1L, machineMapper.selectCount(new QueryWrapper<MdMachine>().eq("mac_code", "MC-013")));
        assertEquals(1L, machineMapper.selectCount(new QueryWrapper<MdMachine>().eq("mac_code", "MC-014")));
    }


    // ------------------------------------------------------------------
    // 复检可重新判定；工单完工后检验记录必须锁定，不能改成 FAIL 造成状态矛盾
    // ------------------------------------------------------------------
    @Test
    @Transactional
    void completedInspectionIsLockedButRetestBeforeFinishIsAllowed() {
        MdMachine machine = machineMapper.selectById(1L);
        String tag = "T-LOCK-" + System.nanoTime();
        ProdOrder order = new ProdOrder();
        order.setOrderNo(tag);
        order.setPlanQty(new BigDecimal("5"));
        order.setFinishedQty(BigDecimal.ZERO);
        order.setQualifiedQty(BigDecimal.ZERO);
        order.setDefectQty(BigDecimal.ZERO);
        order.setStatus("IN_PROGRESS");
        order.setProductName("完工检验锁定测试");
        orderMapper.insert(order);
        ProdOrderStep step = newInspectionStep(order, machine, "DISPATCHED");
        ProdDispatch d = newDispatch(order, step, machine, tag + "-DP");
        productionService.startWork(d.getId(), null);
        productionService.reportWork(new ProductionService.ReportRequest(
                d.getId(), new BigDecimal("5"), BigDecimal.ZERO, 5.0, 0.0,
                null, null, null, null, null, null, null, null, null), false);
        QcInspection ins = latestFinalInspection(step.getId());
        assertNotNull(ins);
        List<QcInspectionItem> items = qcInspectionItemMapper.selectList(new QueryWrapper<QcInspectionItem>()
                .eq("inspection_id", ins.getId()));

        // 第一次终检不合格（超差）
        for (QcInspectionItem it : items) {
            it.setMeasureValue(it.getNominalValue().add(BigDecimal.ONE));
            qualityController.saveItem(it);
        }
        qualityController.judge(ins.getId(), null);
        assertEquals("FAIL", qcInspectionMapper.selectById(ins.getId()).getResult());
        assertEquals("INSPECTING", stepMapper.selectById(step.getId()).getStatus());

        // 同一张检验单录入复检值后重新判定合格 → 正常放行
        for (QcInspectionItem it : items) {
            it.setMeasureValue(it.getNominalValue());
            qualityController.saveItem(it);
        }
        qualityController.judge(ins.getId(), null);
        assertEquals("PASS", qcInspectionMapper.selectById(ins.getId()).getResult());
        assertEquals("FINISHED", stepMapper.selectById(step.getId()).getStatus());
        assertEquals("FINISHED", orderMapper.selectById(order.getId()).getStatus());

        // 完工后：修改实测值 / 删除检验项 / 重新判定都必须被 409 拦截，不能把结论改成 FAIL
        QcInspectionItem before = qcInspectionItemMapper.selectById(items.get(0).getId());
        QcInspectionItem attempt = new QcInspectionItem();
        attempt.setId(before.getId());
        attempt.setInspectionId(ins.getId());
        attempt.setMeasureValue(before.getNominalValue().add(BigDecimal.ONE));
        BizException saveErr = assertThrows(BizException.class, () -> qualityController.saveItem(attempt));
        assertEquals(BizException.CONFLICT, saveErr.getCode());
        QcInspectionItem unchanged = qcInspectionItemMapper.selectById(before.getId());
        assertEquals(0, unchanged.getMeasureValue().compareTo(unchanged.getNominalValue()),
                "锁定后的实测值不能被改写");
        assertEquals("PASS", unchanged.getResult());

        BizException deleteErr = assertThrows(BizException.class,
                () -> qualityController.deleteItem(before.getId()));
        assertEquals(BizException.CONFLICT, deleteErr.getCode());

        BizException judgeErr = assertThrows(BizException.class,
                () -> qualityController.judge(ins.getId(), null));
        assertEquals(BizException.CONFLICT, judgeErr.getCode());
        assertEquals("PASS", qcInspectionMapper.selectById(ins.getId()).getResult());
        assertEquals("FINISHED", stepMapper.selectById(step.getId()).getStatus());
        assertEquals("FINISHED", orderMapper.selectById(order.getId()).getStatus());

        // 通用 /qc/update 与 /qc/save（带 id）同样不能绕锁定改判定结果
        QcInspection genericUpdate = new QcInspection();
        genericUpdate.setId(ins.getId());
        genericUpdate.setResult("FAIL");
        BizException putErr = assertThrows(BizException.class, () -> qualityController.update(genericUpdate));
        assertEquals(BizException.CONFLICT, putErr.getCode());
        QcInspection genericSave = new QcInspection();
        genericSave.setId(ins.getId());
        genericSave.setResult("FAIL");
        BizException postErr = assertThrows(BizException.class, () -> qualityController.save(genericSave));
        assertEquals(BizException.CONFLICT, postErr.getCode());
        assertEquals("PASS", qcInspectionMapper.selectById(ins.getId()).getResult());

        // 篡改 inspectionId，企图把已完工检验项挪到另一张未完工检验单来绕过锁定
        QcInspection other = new QcInspection();
        other.setInspNo(tag + "-OTHER");
        other.setInspType("FINAL");
        other.setSampleQty(1);
        other.setQualifiedQty(0);
        other.setDefectQty(0);
        other.setResult("PENDING");
        other.setInspTime(LocalDateTime.now());
        qcInspectionMapper.insert(other);

        QcInspectionItem hijack = new QcInspectionItem();
        hijack.setId(before.getId());
        hijack.setInspectionId(other.getId());
        hijack.setNominalValue(before.getNominalValue());
        hijack.setMeasureValue(before.getNominalValue().add(BigDecimal.ONE));
        BizException moveErr = assertThrows(BizException.class, () -> qualityController.saveItem(hijack));
        assertEquals(BizException.CONFLICT, moveErr.getCode());
        QcInspectionItem afterHijack = qcInspectionItemMapper.selectById(before.getId());
        assertEquals(ins.getId(), afterHijack.getInspectionId(), "检验项归属不能通过请求体被修改");
        assertEquals("PASS", afterHijack.getResult());
        assertEquals(0, afterHijack.getMeasureValue().compareTo(afterHijack.getNominalValue()));

        // 通用删除入口同样受锁定保护，批量删除中任一已完工则整批拒绝
        BizException delErr = assertThrows(BizException.class, () -> qualityController.delete(ins.getId()));
        assertEquals(BizException.CONFLICT, delErr.getCode());
        BizException batchErr = assertThrows(BizException.class,
                () -> qualityController.deleteBatch(List.of(ins.getId(), other.getId())));
        assertEquals(BizException.CONFLICT, batchErr.getCode());
        assertNotNull(qcInspectionMapper.selectById(ins.getId()));
        assertNotNull(qcInspectionMapper.selectById(other.getId()), "批量删除被拦截时不应部分生效");
        assertNotNull(qcInspectionItemMapper.selectById(before.getId()));

        // 未完工检验单允许删除，且关联检验项一并清理，不能遗留孤儿记录
        QcInspectionItem otherItem = new QcInspectionItem();
        otherItem.setInspectionId(other.getId());
        otherItem.setItemName("外圆直径");
        otherItem.setMeasureValue(new BigDecimal("45.00"));
        otherItem.setResult("PENDING");
        qcInspectionItemMapper.insert(otherItem);
        qualityController.delete(other.getId());
        assertNull(qcInspectionMapper.selectById(other.getId()));
        assertNull(qcInspectionItemMapper.selectById(otherItem.getId()), "删除检验单时应同步清理检验项");
    }

    // ------------------------------------------------------------------
    // 通用 /qc/save（带 id）与 /qc/update 与终检判定并发：同样不能留下 FINISHED + FAIL
    // ------------------------------------------------------------------
    @Test
    void concurrentGenericSaveUpdateAndJudgeNeverLeaveFinishedOrderWithFailInspection() throws Exception {
        List<Long> orderIds = new ArrayList<>();
        List<Long> stepIds = new ArrayList<>();
        List<Long> inspIds = new ArrayList<>();
        List<Long> itemIds = new ArrayList<>();
        try {
            for (String entrance : List.of("save", "update")) {
                for (int round = 0; round < 16; round++) {
                    String tag = "T-CGEN-" + entrance + "-" + System.nanoTime() + "-" + round;
                    ProdOrder order = new ProdOrder();
                    order.setOrderNo(tag);
                    order.setPlanQty(new BigDecimal("5"));
                    order.setFinishedQty(BigDecimal.ZERO);
                    order.setQualifiedQty(BigDecimal.ZERO);
                    order.setDefectQty(BigDecimal.ZERO);
                    order.setStatus("IN_PROGRESS");
                    order.setProductName("通用保存并发测试");
                    orderMapper.insert(order);
                    orderIds.add(order.getId());

                    ProdOrderStep step = new ProdOrderStep();
                    step.setOrderId(order.getId());
                    step.setOrderNo(tag);
                    step.setSeqNo(1);
                    step.setProcName("终检");
                    step.setPlanQty(new BigDecimal("5"));
                    step.setFinishedQty(new BigDecimal("5"));
                    step.setQualifiedQty(new BigDecimal("5"));
                    step.setDefectQty(BigDecimal.ZERO);
                    step.setIsInspection(1);
                    step.setStatus("INSPECTING");
                    stepMapper.insert(step);
                    stepIds.add(step.getId());

                    QcInspection ins = new QcInspection();
                    ins.setInspNo(tag + "-QC");
                    ins.setInspType("FINAL");
                    ins.setOrderId(order.getId());
                    ins.setOrderNo(tag);
                    ins.setStepId(step.getId());
                    ins.setProcName("终检");
                    ins.setSampleQty(1);
                    ins.setQualifiedQty(0);
                    ins.setDefectQty(0);
                    ins.setResult("PENDING");
                    ins.setInspTime(LocalDateTime.now());
                    qcInspectionMapper.insert(ins);
                    inspIds.add(ins.getId());

                    QcInspectionItem item = new QcInspectionItem();
                    item.setInspectionId(ins.getId());
                    item.setItemName("外圆直径");
                    item.setItemType("DIM");
                    item.setNominalValue(new BigDecimal("45"));
                    item.setUpperTol(new BigDecimal("0.02"));
                    item.setLowerTol(new BigDecimal("-0.02"));
                    item.setMeasureValue(new BigDecimal("45.00"));
                    item.setResult("PASS");
                    qcInspectionItemMapper.insert(item);
                    itemIds.add(item.getId());

                    QcInspection tamper = new QcInspection();
                    tamper.setId(ins.getId());
                    tamper.setConclusion("并发改写");

                    ExecutorService pool = Executors.newFixedThreadPool(2);
                    CountDownLatch ready = new CountDownLatch(2);
                    CountDownLatch go = new CountDownLatch(1);
                    CountDownLatch done = new CountDownLatch(2);
                    List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
                    AtomicInteger genericOk = new AtomicInteger();
                    pool.submit(() -> {
                        ready.countDown();
                        try {
                            go.await();
                            if ("save".equals(entrance)) {
                                qualityController.save(tamper);
                            } else {
                                qualityController.update(tamper);
                            }
                            genericOk.incrementAndGet();
                        } catch (BizException be) {
                            // 判定先落锁完工时，通用保存/更新应被 409 锁定拦截
                            if (be.getCode() != BizException.CONFLICT) errors.add(be);
                        } catch (Throwable t) {
                            errors.add(t);
                        } finally {
                            done.countDown();
                        }
                    });
                    pool.submit(() -> {
                        ready.countDown();
                        try {
                            go.await();
                            qualityController.judge(ins.getId(), null);
                        } catch (Throwable t) {
                            errors.add(t);
                        } finally {
                            done.countDown();
                        }
                    });
                    assertTrue(ready.await(5, TimeUnit.SECONDS));
                    go.countDown();
                    assertTrue(done.await(20, TimeUnit.SECONDS),
                            entrance + " 第 " + round + " 轮并发保存/判定超时");
                    pool.shutdownNow();
                    assertTrue(errors.isEmpty(),
                            entrance + " 第 " + round + " 轮并发不应出现意外异常：" + errors);

                    ProdOrder o = orderMapper.selectById(order.getId());
                    assertEquals("FINISHED", o.getStatus(),
                            entrance + " 第 " + round + " 轮终检 PASS 后工单应完工");
                    QcInspection finalIns = qcInspectionMapper.selectById(ins.getId());
                    assertEquals("PASS", finalIns.getResult(),
                            entrance + " 第 " + round + " 轮工单完工后检验单必须保持 PASS（通用成功次数="
                                    + genericOk.get() + "）");
                    assertNotEquals("并发改写", finalIns.getConclusion(),
                            entrance + " 第 " + round + " 轮判定完工后通用入口不能继续覆盖检验单");
                }
            }
        } finally {
            for (Long itemId : itemIds) qcInspectionItemMapper.deleteById(itemId);
            for (Long insId : inspIds) qcInspectionMapper.deleteById(insId);
            for (Long id : stepIds) stepMapper.deleteById(id);
            for (Long id : orderIds) orderMapper.deleteById(id);
        }
    }

    // ------------------------------------------------------------------
    // 检验录入与终检判定并发：不允许出现「工单已 FINISHED，检验项却变成 FAIL」
    // ------------------------------------------------------------------
    @Test
    void concurrentSaveItemAndJudgeNeverLeaveFinishedOrderWithFailItem() throws Exception {
        List<Long> orderIds = new ArrayList<>();
        List<Long> stepIds = new ArrayList<>();
        List<Long> inspIds = new ArrayList<>();
        List<Long> itemIds = new ArrayList<>();
        try {
            for (int round = 0; round < 12; round++) {
                String tag = "T-CJUDGE-" + System.nanoTime() + "-" + round;
                ProdOrder order = new ProdOrder();
                order.setOrderNo(tag);
                order.setPlanQty(new BigDecimal("5"));
                order.setFinishedQty(BigDecimal.ZERO);
                order.setQualifiedQty(BigDecimal.ZERO);
                order.setDefectQty(BigDecimal.ZERO);
                order.setStatus("IN_PROGRESS");
                order.setProductName("检验并发测试");
                orderMapper.insert(order);
                orderIds.add(order.getId());

                ProdOrderStep step = new ProdOrderStep();
                step.setOrderId(order.getId());
                step.setOrderNo(tag);
                step.setSeqNo(1);
                step.setProcName("终检");
                step.setPlanQty(new BigDecimal("5"));
                step.setFinishedQty(new BigDecimal("5"));
                step.setQualifiedQty(new BigDecimal("5"));
                step.setDefectQty(BigDecimal.ZERO);
                step.setIsInspection(1);
                step.setStatus("INSPECTING");
                stepMapper.insert(step);
                stepIds.add(step.getId());

                QcInspection ins = new QcInspection();
                ins.setInspNo(tag + "-QC");
                ins.setInspType("FINAL");
                ins.setOrderId(order.getId());
                ins.setOrderNo(tag);
                ins.setStepId(step.getId());
                ins.setProcName("终检");
                ins.setSampleQty(1);
                ins.setQualifiedQty(0);
                ins.setDefectQty(0);
                ins.setResult("PENDING");
                ins.setInspTime(LocalDateTime.now());
                qcInspectionMapper.insert(ins);
                inspIds.add(ins.getId());

                QcInspectionItem item = new QcInspectionItem();
                item.setInspectionId(ins.getId());
                item.setItemName("外圆直径");
                item.setItemType("DIM");
                item.setNominalValue(new BigDecimal("45"));
                item.setUpperTol(new BigDecimal("0.02"));
                item.setLowerTol(new BigDecimal("-0.02"));
                item.setMeasureValue(new BigDecimal("45.00"));
                item.setResult("PASS");
                qcInspectionItemMapper.insert(item);
                itemIds.add(item.getId());

                QcInspectionItem failAttempt = new QcInspectionItem();
                failAttempt.setId(item.getId());
                failAttempt.setInspectionId(ins.getId());
                failAttempt.setNominalValue(new BigDecimal("45"));
                failAttempt.setUpperTol(new BigDecimal("0.02"));
                failAttempt.setLowerTol(new BigDecimal("-0.02"));
                failAttempt.setMeasureValue(new BigDecimal("50"));
                failAttempt.setResult("PASS");

                ExecutorService pool = Executors.newFixedThreadPool(2);
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch go = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(2);
                List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        qualityController.saveItem(failAttempt);
                    } catch (BizException be) {
                        // 判定先落锁并完工时，写入应被 409 锁定拦截
                        if (be.getCode() != BizException.CONFLICT) errors.add(be);
                    } catch (Throwable t) {
                        errors.add(t);
                    } finally {
                        done.countDown();
                    }
                });
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        qualityController.judge(ins.getId(), null);
                    } catch (Throwable t) {
                        errors.add(t);
                    } finally {
                        done.countDown();
                    }
                });
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                go.countDown();
                assertTrue(done.await(20, TimeUnit.SECONDS), "第 " + round + " 轮并发写入/判定超时");
                pool.shutdownNow();
                assertTrue(errors.isEmpty(), "第 " + round + " 轮并发不应出现意外异常：" + errors);

                ProdOrder o = orderMapper.selectById(order.getId());
                ProdOrderStep st = stepMapper.selectById(step.getId());
                QcInspection in = qcInspectionMapper.selectById(ins.getId());
                QcInspectionItem it = qcInspectionItemMapper.selectById(item.getId());
                // 结果只允许两种一致状态：判定先完成则全部 PASS/FINISHED；
                // 写入先完成则全部 FAIL/INSPECTING/IN_PROGRESS。绝不允许 FINISHED 与 FAIL 并存。
                if ("FINISHED".equals(o.getStatus())) {
                    assertEquals("FINISHED", st.getStatus(), "第 " + round + " 轮工单完工时工序必须同步完工");
                    assertEquals("PASS", in.getResult(), "第 " + round + " 轮工单完工时检验单必须为 PASS");
                    assertEquals("PASS", it.getResult(), "第 " + round + " 轮工单完工后检验项不能是 FAIL");
                } else {
                    assertEquals("IN_PROGRESS", o.getStatus(), "第 " + round + " 轮工单状态异常");
                    assertEquals("INSPECTING", st.getStatus(), "第 " + round + " 轮工序应保持在终检中");
                    assertEquals("FAIL", in.getResult(), "第 " + round + " 轮检验单应判定为 FAIL");
                    assertEquals("FAIL", it.getResult(), "第 " + round + " 轮检验项应写入 FAIL");
                }
            }
        } finally {
            for (Long itemId : itemIds) qcInspectionItemMapper.deleteById(itemId);
            for (Long insId : inspIds) qcInspectionMapper.deleteById(insId);
            for (Long id : stepIds) stepMapper.deleteById(id);
            for (Long id : orderIds) orderMapper.deleteById(id);
        }
    }

}
