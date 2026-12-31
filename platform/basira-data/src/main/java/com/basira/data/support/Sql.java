package com.basira.data.support;

import com.basira.data.domain.DataErrors;
import com.basira.sdk.core.error.BasiraException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.postgresql.util.PGobject;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;

/** JDBC 小工具：JSONB、数组、时间的转换，查询超时。 */
public final class Sql {

    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    private Sql() {
    }

    public static PGobject jsonb(Object value) {
        try {
            PGobject o = new PGobject();
            o.setType("jsonb");
            o.setValue(value == null ? null : value instanceof String s ? s : JSON.writeValueAsString(value));
            return o;
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    public static Map<String, Object> map(ResultSet rs, String col) throws SQLException {
        String s = rs.getString(col);
        try {
            return s == null ? null : JSON.readValue(s, new TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            throw new SQLException(e);
        }
    }

    public static List<Object> list(ResultSet rs, String col) throws SQLException {
        String s = rs.getString(col);
        try {
            return s == null ? null : JSON.readValue(s, new TypeReference<List<Object>>() { });
        } catch (Exception e) {
            throw new SQLException(e);
        }
    }

    /** JSON 数组文本 → 对象列表。 */
    /** JSON 文本 → Map、List 或标量；null 文本返回 null。 */
    public static Object parse(String text) {
        if (text == null) {
            return null;
        }
        try {
            return JSON.readValue(text, Object.class);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static List<Map<String, Object>> parseList(String text) {
        try {
            return text == null ? List.of() : JSON.readValue(text, new TypeReference<List<Map<String, Object>>>() { });
        } catch (Exception e) {
            throw new IllegalStateException("Malformed JSON array", e);
        }
    }

    /** ISO-8601 时间；为空返回 null，格式错误抛出“字段不合法”。 */
    public static Instant instantOrNull(Object v) {
        if (v == null || v.toString().isBlank()) {
            return null;
        }
        try {
            return Instant.parse(v.toString());
        } catch (java.time.format.DateTimeParseException e) {
            throw new com.basira.sdk.core.error.BasiraException(com.basira.data.domain.DataErrors.BAD_REQUEST,
                    com.basira.sdk.core.error.Msg.of("data.field", "time"));
        }
    }

    public static List<String> strings(ResultSet rs, String col) throws SQLException {
        Array a = rs.getArray(col);
        return a == null ? List.of() : List.of((String[]) a.getArray());
    }

    public static String[] array(Collection<String> values) {
        return values == null ? new String[0] : values.toArray(String[]::new);
    }

    public static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    public static Instant instant(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    public static String iso(ResultSet rs, String col) throws SQLException {
        Instant i = instant(rs, col);
        return i == null ? null : i.toString();
    }

    public static Double dbl(ResultSet rs, String col) throws SQLException {
        double d = rs.getDouble(col);
        return rs.wasNull() ? null : d;
    }

    public static Integer integer(ResultSet rs, String col) throws SQLException {
        int d = rs.getInt(col);
        return rs.wasNull() ? null : d;
    }

    public static Long lng(ResultSet rs, String col) throws SQLException {
        long d = rs.getLong(col);
        return rs.wasNull() ? null : d;
    }

    /** 在当前事务中限制语句执行时间（《数据知识服务详细设计》5.3）；必须在事务内调用。 */
    public static void timeout(JdbcTemplate jdbc, int ms) {
        jdbc.execute("SET LOCAL statement_timeout = " + Math.max(100, ms));
    }

    /** 把查询超时转换为 DATA-LIMIT-0001。 */
    public static RuntimeException translate(RuntimeException e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof QueryTimeoutException || (t instanceof SQLException s && "57014".equals(s.getSQLState()))) {
                return new BasiraException(DataErrors.QUERY_LIMIT);
            }
            t = t.getCause();
        }
        return e;
    }

    /** 转义 LIKE 通配符。 */
    public static String likeEscape(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
