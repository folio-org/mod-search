package org.folio.search.service.system;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;

import java.util.Map;
import liquibase.exception.LiquibaseException;
import org.folio.search.configuration.properties.SystemProperties;
import org.folio.spring.liquibase.FolioSpringLiquibase;
import org.folio.spring.testing.type.UnitTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.liquibase.autoconfigure.LiquibaseProperties;

@UnitTest
@ExtendWith(MockitoExtension.class)
class SystemSchemaInitializerTest {

  private static final String SYSTEM_SCHEMA = "mod_search_v2__system";
  private static final String SYSTEM_CHANGELOG = "classpath:changelog/changelog-system.xml";
  private static final String TENANT_CHANGELOG = "classpath:changelog/changelog-master.xml";

  @Mock
  private FolioSpringLiquibase folioSpringLiquibase;

  private LiquibaseProperties liquibaseProperties;
  private SystemSchemaInitializer initializer;

  @BeforeEach
  void setUp() {
    liquibaseProperties = new LiquibaseProperties();
    liquibaseProperties.setChangeLog(TENANT_CHANGELOG);
    initializer = new SystemSchemaInitializer(liquibaseProperties, folioSpringLiquibase,
      SystemProperties.of(SYSTEM_SCHEMA, SYSTEM_CHANGELOG));
  }

  @Test
  void afterPropertiesSet_passesSystemSchemaNameAndRestoresTenantSettings() throws LiquibaseException {
    liquibaseProperties.setParameters(Map.of("other", "value"));

    initializer.afterPropertiesSet();

    var order = inOrder(folioSpringLiquibase);
    var parametersCaptor = ArgumentCaptor.<Map<String, String>>captor();
    order.verify(folioSpringLiquibase).setChangeLog(SYSTEM_CHANGELOG);
    order.verify(folioSpringLiquibase).setDefaultSchema(SYSTEM_SCHEMA);
    order.verify(folioSpringLiquibase).setChangeLogParameters(parametersCaptor.capture());
    order.verify(folioSpringLiquibase).performLiquibaseUpdate();
    order.verify(folioSpringLiquibase).setChangeLog(TENANT_CHANGELOG);
    order.verify(folioSpringLiquibase).setChangeLogParameters(Map.of("other", "value"));
    assertThat(parametersCaptor.getValue())
      .containsEntry(SystemSchemaInitializer.SYSTEM_SCHEMA_NAME_PARAMETER, SYSTEM_SCHEMA)
      .containsEntry("other", "value");
  }

  @Test
  void afterPropertiesSet_restoresTenantSettingsWhenUpdateFails() throws LiquibaseException {
    doThrow(new LiquibaseException("failed")).when(folioSpringLiquibase).performLiquibaseUpdate();

    assertThatThrownBy(() -> initializer.afterPropertiesSet()).isInstanceOf(LiquibaseException.class);

    verify(folioSpringLiquibase).setChangeLog(TENANT_CHANGELOG);
    verify(folioSpringLiquibase).setChangeLogParameters(null);
    verify(folioSpringLiquibase).setChangeLogParameters(anyMap());
  }
}
