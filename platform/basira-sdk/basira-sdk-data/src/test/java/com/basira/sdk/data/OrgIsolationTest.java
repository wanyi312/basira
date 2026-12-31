package com.basira.sdk.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.basira.sdk.context.ActorType;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.Delegation;
import com.basira.sdk.context.OrgType;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.test.TestPostgres;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

@SpringJUnitConfig(OrgIsolationTest.Config.class)
class OrgIsolationTest {

    static final String DB = TestPostgres.createDatabase("sdkdata");
    static final List<String> CROSS_ORG_EVENTS = new ArrayList<>();

    static {
        TestPostgres.execAsAdmin(DB, """
                CREATE TABLE intel_item (id VARCHAR(40) PRIMARY KEY, org_id VARCHAR(32) NOT NULL, title TEXT);
                CREATE TABLE private_note (id VARCHAR(40) PRIMARY KEY, org_id VARCHAR(32) NOT NULL,
                                           item_id VARCHAR(40), body TEXT);
                """ + OrgRls.enableSql("intel_item", true) + "\n" + OrgRls.enableSql("private_note", false));
    }

    @Configuration
    @EnableAspectJAutoProxy
    @EnableTransactionManagement
    @MapperScan(basePackageClasses = IntelItemMapper.class, annotationClass = org.apache.ibatis.annotations.Mapper.class)
    static class Config {
        @Bean
        DataSource dataSource() {
            return new OrgAwareDataSource(TestPostgres.appDataSource(DB));
        }

        @Bean
        PlatformTransactionManager txManager(DataSource ds) {
            return new DataSourceTransactionManager(ds);
        }

        @Bean
        SqlSessionFactory sqlSessionFactory(DataSource ds) throws Exception {
            MybatisPlusInterceptor plugins = new MybatisPlusInterceptor();
            plugins.addInnerInterceptor(new OrgDataInnerInterceptor(new OrgTableRegistry()));
            var f = new MybatisSqlSessionFactoryBean();
            f.setDataSource(ds);
            f.setPlugins(plugins);
            var cfg = new com.baomidou.mybatisplus.core.MybatisConfiguration();
            cfg.setMapUnderscoreToCamelCase(true);
            f.setConfiguration(cfg);
            return f.getObject();
        }

        @Bean
        CrossOrgAccessAspect crossOrgAccessAspect() {
            return new CrossOrgAccessAspect(List.of((ctx, m, reason) -> CROSS_ORG_EVENTS.add(ctx.actorId() + ":" + reason)));
        }

        @Bean
        ArchiveJob archiveJob(IntelItemMapper mapper) {
            return new ArchiveJob(mapper);
        }
    }

    @Autowired IntelItemMapper items;
    @Autowired PrivateNoteMapper notes;
    @Autowired ArchiveJob archiveJob;

    final JdbcTemplate admin = new JdbcTemplate(TestPostgres.adminDataSource(DB));

    @BeforeEach
    void seed() {
        admin.execute("TRUNCATE intel_item, private_note");
        admin.update("INSERT INTO intel_item VALUES ('A-1','ORG-A','a'),('B-1','ORG-B','b'),('P-1','PUBLIC','p')");
        admin.update("INSERT INTO private_note VALUES ('NA','ORG-A','P-1','a note'),('NB','ORG-B','P-1','b note')");
        CROSS_ORG_EVENTS.clear();
    }

    @AfterEach
    void clear() {
        ContextHolder.clear();
    }

    static BasiraContext user(String org) {
        return new BasiraContext("t", ActorType.USER, "ACC-" + org, org, OrgType.TENANT, Set.of(), Set.of(), null, "S", null);
    }

    @Test
    void readsSeeOwnOrgPlusPublicOnlyWherePublicReadable() {
        ContextHolder.set(user("ORG-A"));
        assertThat(items.allIds()).containsExactly("A-1", "P-1");
        assertThat(items.selectList(null)).extracting(i -> i.id).containsExactlyInAnyOrder("A-1", "P-1");
        assertThat(items.selectById("B-1")).isNull();
        assertThat(notes.selectList(null)).extracting(n -> n.id).containsExactly("NA");
        // JOIN 与子查询里的表同样加条件
        assertThat(items.notesJoinItems()).containsExactly("NA");
        assertThat(items.itemsWithNotes()).containsExactly("P-1");
        ContextHolder.set(user("ORG-B"));
        assertThat(items.allIds()).containsExactly("B-1", "P-1");
    }

    @Test
    void noContextFailsClosed() {
        assertThatThrownBy(() -> items.allIds()).hasRootCauseInstanceOf(BasiraException.class)
                .rootCause().hasMessageContaining("组织上下文");
    }

    @Test
    void rlsBackstopsQueriesThatSkipTheInterceptor() {
        ContextHolder.set(user("ORG-A"));
        assertThat(items.allIdsWithoutInterceptor()).containsExactly("A-1", "P-1");
        // 绕过拦截器写其他组织的数据，被行级安全拒绝
        assertThatThrownBy(() -> items.insertWithoutInterceptor("X-2", "ORG-B"))
                .hasMessageContaining("row-level security");
        ContextHolder.clear();
        assertThat(items.allIdsWithoutInterceptor()).isEmpty();
    }

    @Test
    void insertFillsOrgAndRejectsOtherOrgs() {
        ContextHolder.set(user("ORG-A"));
        items.insert(new IntelItem("A-2", null, "new"));
        assertThat(admin.queryForObject("SELECT org_id FROM intel_item WHERE id='A-2'", String.class)).isEqualTo("ORG-A");

        assertThatThrownBy(() -> items.insert(new IntelItem("A-3", "ORG-B", "x")))
                .rootCause().extracting(e -> ((BasiraException) e).errorCode()).isEqualTo(SdkErrors.CROSS_ORG_WRITE);
        assertThatThrownBy(() -> items.insertLiteralOtherOrg())
                .rootCause().extracting(e -> ((BasiraException) e).errorCode()).isEqualTo(SdkErrors.CROSS_ORG_WRITE);
        assertThatThrownBy(() -> items.moveToOtherOrg())
                .rootCause().extracting(e -> ((BasiraException) e).errorCode()).isEqualTo(SdkErrors.CROSS_ORG_WRITE);
        // 用户不能写 PUBLIC：组织由上下文决定，实体上写 PUBLIC 视为跨组织
        assertThatThrownBy(() -> items.insert(new IntelItem("A-4", "PUBLIC", "x"))).rootCause()
                .extracting(e -> ((BasiraException) e).errorCode()).isEqualTo(SdkErrors.CROSS_ORG_WRITE);
    }

    @Test
    void updatesAndDeletesCannotTouchOtherOrgsOrPublicRows() {
        ContextHolder.set(user("ORG-A"));
        IntelItem b = new IntelItem("B-1", null, "hijack");
        assertThat(items.updateById(b)).isZero();
        assertThat(items.deleteById("B-1")).isZero();
        assertThat(items.deleteById("P-1")).isZero(); // 公共数据可读不可改
        assertThat(items.deleteById("A-1")).isEqualTo(1);
        assertThat(admin.queryForObject("SELECT count(*) FROM intel_item", Integer.class)).isEqualTo(2);
    }

    @Test
    void publicWritesRequireServiceWithPermission() {
        ContextHolder.set(BasiraContext.service("source-service", "PUBLIC", Set.of("data.public:write"), "t"));
        items.insert(new IntelItem("P-2", null, "news"));
        assertThat(admin.queryForObject("SELECT org_id FROM intel_item WHERE id='P-2'", String.class)).isEqualTo("PUBLIC");

        ContextHolder.set(BasiraContext.service("business-service", "PUBLIC", Set.of(), "t"));
        assertThatThrownBy(() -> items.insert(new IntelItem("P-3", null, "x"))).rootCause()
                .extracting(e -> ((BasiraException) e).errorCode()).isEqualTo(SdkErrors.PUBLIC_WRITE_DENIED);
    }

    @Test
    void readOnlyDelegationCanReadButNotWrite() {
        ContextHolder.set(new BasiraContext("t", ActorType.USER, "ACC-SYS", "ORG-A", OrgType.TENANT, Set.of(), Set.of(),
                new Delegation("DLG-1", "PLATFORM", true, Set.of(), Set.of()), "S", null));
        assertThat(items.allIds()).containsExactly("A-1", "P-1");
        assertThatThrownBy(() -> items.deleteById("A-1")).rootCause()
                .extracting(e -> ((BasiraException) e).errorCode()).isEqualTo(SdkErrors.DELEGATION_READ_ONLY);
    }

    @Test
    void crossOrgAccessSeesEverythingAndIsReported() {
        ContextHolder.set(BasiraContext.service("data-service", "PLATFORM", Set.of(), "t"));
        assertThat(archiveJob.allOrgs()).containsExactly("A-1", "B-1", "P-1");
        assertThat(CROSS_ORG_EVENTS).containsExactly("data-service:组织归档");
        // 例外结束后恢复隔离：平台组织只能看到公共数据
        assertThat(items.allIdsWithoutInterceptor()).containsExactly("P-1");
    }

    @Test
    void rlsPolicySqlIsGeneratedOnlyForSafeNames() {
        assertThat(OrgRls.enableSql("t1", false)).contains("FORCE ROW LEVEL SECURITY").doesNotContain("PUBLIC");
        assertThatThrownBy(() -> OrgRls.enableSql("t; drop", false)).isInstanceOf(IllegalArgumentException.class);
        assertThat(Map.of()).isEmpty();
    }
}
