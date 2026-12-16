package org.folio.search.service.system;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import javax.sql.DataSource;
import org.folio.spring.liquibase.FolioSpringLiquibase;
import org.folio.spring.testing.extension.EnablePostgres;
import org.folio.spring.testing.type.IntegrationTest;
import org.folio.support.config.TestNoOpCacheConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.boot.test.autoconfigure.json.AutoConfigureJson;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Reproduces a side-by-side deployment: the default system schema already holds known_tenant (created by another
 * mod-search instance), and a second instance runs the system changelog with its own SYSTEM_SCHEMA_NAME.
 */
@IntegrationTest
@JdbcTest
@EnablePostgres
@AutoConfigureJson
@Import(TestNoOpCacheConfig.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class SystemSchemaChangelogIT {

  private static final String CUSTOM_SYSTEM_SCHEMA = "mod_search_it_v2__system";
  private static final String TABLE_EXISTS_SQL =
    "SELECT EXISTS(SELECT 1 FROM information_schema.tables WHERE table_schema = ? AND table_name = 'known_tenant')";

  private @Autowired DataSource dataSource;
  private @Autowired JdbcTemplate jdbcTemplate;

  @Test
  void systemChangelog_createsKnownTenantInConfiguredSchema_whenDefaultSchemaAlreadyHasIt() throws Exception {
    jdbcTemplate.execute("CREATE SCHEMA IF NOT EXISTS mod_search__system");
    jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS mod_search__system.known_tenant (id VARCHAR(255) PRIMARY KEY)");

    var liquibase = new FolioSpringLiquibase();
    liquibase.setDataSource(dataSource);
    liquibase.setResourceLoader(new DefaultResourceLoader());
    liquibase.setChangeLog("classpath:changelog/changelog-system.xml");
    liquibase.setDefaultSchema(CUSTOM_SYSTEM_SCHEMA);
    liquibase.setChangeLogParameters(
      Map.of(SystemSchemaInitializer.SYSTEM_SCHEMA_NAME_PARAMETER, CUSTOM_SYSTEM_SCHEMA));

    liquibase.performLiquibaseUpdate();

    assertThat(jdbcTemplate.queryForObject(TABLE_EXISTS_SQL, Boolean.class, CUSTOM_SYSTEM_SCHEMA)).isTrue();
  }
}
