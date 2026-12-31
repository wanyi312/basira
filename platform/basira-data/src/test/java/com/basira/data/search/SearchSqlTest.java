package com.basira.data.search;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** 语义检索语句的拼接（测试库没有 pgvector，集成测试走不到这条语句）。 */
class SearchSqlTest {

    @Test
    void filtersAreSeparatedFromOrderBy() {
        String sql = SearchService.semanticSql(" AND a.language = ? AND a.captured_at >= ?");
        assertThat(sql).contains("a.captured_at >= ?\nORDER BY a.id, n.dist");
        assertThat(sql).doesNotContainPattern("\\?ORDER");
        assertThat(SearchService.semanticSql("")).contains("'FAILED')\nORDER BY a.id, n.dist");
    }
}
