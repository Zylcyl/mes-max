package com.mesmax;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mesmax.board.MachineSimulator;
import com.mesmax.common.BizException;
import com.mesmax.common.CodeGen;
import com.mesmax.common.DateTimes;
import com.mesmax.common.PermRegistry;
import com.mesmax.entity.*;
import com.mesmax.mapper.*;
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
            st.execute("INSERT INTO prod_order (order_no) VALUES ('" + head + "0001'), ('" + head + "0009')");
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
}
