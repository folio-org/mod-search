package org.folio.search.service.system;

import java.util.HashMap;
import liquibase.exception.LiquibaseException;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.folio.search.configuration.properties.SystemProperties;
import org.folio.spring.liquibase.FolioSpringLiquibase;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.liquibase.autoconfigure.LiquibaseProperties;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Log4j2
public class SystemSchemaInitializer implements InitializingBean {

  static final String SYSTEM_SCHEMA_NAME_PARAMETER = "systemSchemaName";

  private final LiquibaseProperties liquibaseProperties;
  private final FolioSpringLiquibase folioSpringLiquibase;
  private final SystemProperties systemProperties;

  /**
   * Performs database update using {@link FolioSpringLiquibase} and then returns previous configuration for this bean.
   *
   * @throws LiquibaseException - if liquibase update failed.
   */
  @Override
  public void afterPropertiesSet() throws LiquibaseException {
    log.info("Starting liquibase update for system [schema: {}]", systemProperties.getSchemaName());

    var defaultParameters = liquibaseProperties.getParameters();
    var systemParameters = defaultParameters == null ? new HashMap<String, String>()
                                                     : new HashMap<>(defaultParameters);
    systemParameters.put(SYSTEM_SCHEMA_NAME_PARAMETER, systemProperties.getSchemaName());

    folioSpringLiquibase.setChangeLog(systemProperties.getChangeLog());
    folioSpringLiquibase.setDefaultSchema(systemProperties.getSchemaName());
    folioSpringLiquibase.setChangeLogParameters(systemParameters);

    try {
      folioSpringLiquibase.performLiquibaseUpdate();
    } finally {
      folioSpringLiquibase.setChangeLog(liquibaseProperties.getChangeLog());
      folioSpringLiquibase.setDefaultSchema(liquibaseProperties.getDefaultSchema());
      folioSpringLiquibase.setChangeLogParameters(defaultParameters);
    }

    log.info("Completed liquibase update for system");
  }
}
