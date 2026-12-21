package com.mesmax.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 业务单号生成器。
 *
 * <p>格式：{@code 前缀 + yyyyMMdd + 至少4位序号}，例如 {@code WO202609210001}（工单）。
 *
 * <p>序号持久化在 {@code sys_sequence} 表中（按「前缀_日期」分行），每次取号在事务内
 * 对序号行做原子自增，并先与业务表当天已有最大单号对齐 —— 这样：
 * <ul>
 *   <li>进程重启、多实例部署下不会从头重复；</li>
 *   <li>老库升级（当天已有 {@code …0001} 而序列表才刚建）不会从 0001 重新发号；</li>
 *   <li>序列表暂时不可用、降级为内存发号后，恢复正常时会跳过错号段，不会与业务表已有单号撞车；</li>
 *   <li>序号超过 9999 后自然进位为 5 位，不再取模回绕。</li>
 * </ul>
 */
public final class CodeGen {

    private static final Logger log = LoggerFactory.getLogger(CodeGen.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 前缀 → 业务表与单号列（用于对齐已有最大单号；全部为内部常量，不拼接外部输入）。 */
    private static final Map<String, String[]> SOURCES = new LinkedHashMap<>();

    static {
        SOURCES.put("WO", new String[]{"prod_order", "order_no"});
        SOURCES.put("DP", new String[]{"prod_dispatch", "dispatch_no"});
        SOURCES.put("RP", new String[]{"prod_task_report", "report_no"});
        SOURCES.put("QC", new String[]{"qc_inspection", "insp_no"});
        SOURCES.put("NC", new String[]{"qc_defect", "defect_no"});
        SOURCES.put("TG", new String[]{"tool_grind", "grind_no"});
        SOURCES.put("FT", new String[]{"eq_fault", "fault_no"});
        SOURCES.put("MT", new String[]{"eq_maint_order", "maint_no"});
        SOURCES.put("MP", new String[]{"eq_maint_plan", "plan_code"});
        SOURCES.put("AN", new String[]{"prod_andon", "andon_no"});
        SOURCES.put("TL", new String[]{"tool_ledger", "tool_code"});
    }

    /**
     * 降级发号器：从 900000 起跳，远离正常序号区间，避免数据库恢复后的常规取号在短期内撞上降级号。
     * 真正兜底靠两条：恢复后与业务表最大单号对齐；启动时 {@link #reconcile()} 补齐序列表。
     */
    private static final AtomicLong FALLBACK = new AtomicLong(900000L);
    /** 每个序号键最近一次降级发出的值，数据库恢复后取号会至少越过它。 */
    private static final Map<String, Long> FALLBACK_LAST = new ConcurrentHashMap<>();
    private static final Object LOCK = new Object();

    private static volatile DataSource dataSource;

    private CodeGen() {
    }

    /** 由启动引导注入数据源，序号从此持久化到数据库。 */
    public static void configure(DataSource ds) {
        dataSource = ds;
    }

    public static String next(String prefix) {
        String day = LocalDate.now().format(DAY);
        String key = prefix + "_" + day;
        long seq = nextSeq(prefix, day, key);
        return prefix + day + String.format("%04d", seq);
    }

    /**
     * 启动对账：把今天各前缀的序号行抬到业务表已有最大单号之上。
     *
     * <p>覆盖「升级前当天已有单据」「降级期间已发出并落库的单号」在重启后序列表落后的情况。
     */
    public static void reconcile() {
        DataSource ds = dataSource;
        if (ds == null) return;
        String day = LocalDate.now().format(DAY);
        synchronized (LOCK) {
            try (Connection conn = ds.getConnection()) {
                for (String prefix : SOURCES.keySet()) {
                    String key = prefix + "_" + day;
                    try {
                        long existing = maxExisting(conn, prefix, day);
                        if (existing <= 0) continue;
                        long current = selectValue(conn, key, false);
                        if (current < existing) {
                            if (current < 0) {
                                try {
                                    insertValue(conn, key, existing);
                                } catch (SQLException dup) {
                                    updateValue(conn, key, existing);
                                }
                            } else {
                                updateValue(conn, key, existing);
                            }
                        }
                    } catch (SQLException e) {
                        log.warn("单号对账失败（{}）：{}", prefix, e.getMessage());
                    }
                }
            } catch (SQLException e) {
                log.warn("单号对账无法连接数据库：{}", e.getMessage());
            }
        }
    }

    private static long nextSeq(String prefix, String day, String key) {
        DataSource ds = dataSource;
        if (ds == null) return fallbackNext(key);
        synchronized (LOCK) {
            try (Connection conn = ds.getConnection()) {
                boolean autoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    long value = bump(conn, prefix, day, key);
                    conn.commit();
                    FALLBACK_LAST.remove(key);
                    return value;
                } catch (SQLException e) {
                    conn.rollback();
                    throw e;
                } finally {
                    conn.setAutoCommit(autoCommit);
                }
            } catch (SQLException e) {
                log.warn("单号序号表不可用（{}），本进程降级为内存自增；恢复后会自动跳过错号段", e.getMessage());
                return fallbackNext(key);
            }
        }
    }

    private static long fallbackNext(String key) {
        long v = FALLBACK.incrementAndGet();
        FALLBACK_LAST.merge(key, v, Math::max);
        return v;
    }

    /** 在事务内对序号行自增并返回新值；行不存在时先插入，插入前与业务表已有最大单号对齐。 */
    private static long bump(Connection conn, String prefix, String day, String key) throws SQLException {
        long existing = maxExisting(conn, prefix, day);
        long floor = Math.max(existing, FALLBACK_LAST.getOrDefault(key, 0L));
        long current = selectValue(conn, key, true);
        if (current < 0) {
            long next = floor + 1;
            try {
                insertValue(conn, key, next);
                return next;
            } catch (SQLException dup) {
                // 并发插入冲突：说明另一个实例/事务刚建好该行，改为在行锁上自增
                current = selectValue(conn, key, true);
                if (current < 0) throw dup;
            }
        }
        long next = Math.max(current, floor) + 1;
        updateValue(conn, key, next);
        return next;
    }

    /**
     * 业务表当天已有最大数字序号；未知前缀或没有记录返回 0。
     *
     * <p>不能只按长度取一条再解析：用户可能手工录入 {@code WO20261221-CUSTOM} 这类自定义单号，
     * 它比纯数字单号更长，排在最前面时会导致解析失败而漏掉 {@code WO202612210001}。
     * 这里遍历当天所有匹配单号，只采信纯数字后缀取最大值。
     */
    private static long maxExisting(Connection conn, String prefix, String day) throws SQLException {
        String[] src = SOURCES.get(prefix);
        if (src == null) return 0;
        String table = src[0];
        String column = src[1];
        String head = prefix + day;
        String sql = "SELECT " + column + " FROM " + table + " WHERE " + column + " LIKE ?";
        long max = 0;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, head + "%");
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String code = rs.getString(1);
                    if (code == null || !code.startsWith(head)) continue;
                    String suffix = code.substring(head.length());
                    if (suffix.isEmpty()) continue;
                    boolean digits = true;
                    for (int i = 0; i < suffix.length(); i++) {
                        if (!Character.isDigit(suffix.charAt(i))) {
                            digits = false;
                            break;
                        }
                    }
                    if (!digits) continue;
                    try {
                        max = Math.max(max, Long.parseLong(suffix));
                    } catch (NumberFormatException ignored) {
                        // 超长数字串按无效单号忽略
                    }
                }
            }
        }
        return max;
    }

    private static long selectValue(Connection conn, String key, boolean forUpdate) throws SQLException {
        String sql = "SELECT seq_value FROM sys_sequence WHERE seq_key = ?" + (forUpdate ? " FOR UPDATE" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : -1;
            }
        }
    }

    private static void insertValue(Connection conn, String key, long value) throws SQLException {
        try (PreparedStatement ins = conn.prepareStatement(
                "INSERT INTO sys_sequence (seq_key, seq_value, update_time) VALUES (?, ?, CURRENT_TIMESTAMP)")) {
            ins.setString(1, key);
            ins.setLong(2, value);
            ins.executeUpdate();
        }
    }

    private static void updateValue(Connection conn, String key, long value) throws SQLException {
        try (PreparedStatement up = conn.prepareStatement(
                "UPDATE sys_sequence SET seq_value = ?, update_time = CURRENT_TIMESTAMP WHERE seq_key = ?")) {
            up.setLong(1, value);
            up.setString(2, key);
            up.executeUpdate();
        }
    }
}
