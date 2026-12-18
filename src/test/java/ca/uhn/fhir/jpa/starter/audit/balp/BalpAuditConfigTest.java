package ca.uhn.fhir.jpa.starter.audit.balp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import ca.uhn.fhir.context.ConfigurationException;
import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.dao.tx.IHapiTransactionService;
import ca.uhn.fhir.jpa.search.cache.ISearchCacheSvc;
import ca.uhn.fhir.jpa.starter.AppProperties;

class BalpAuditConfigTest {

	private static final String INTERCEPTOR = BalpCaptureInterceptor.class.getName();

	@Test
	void createsNoBeansByDefault() {
		runner(FhirContext.forR4Cached(), listing()).run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).doesNotHaveBean(BalpCaptureInterceptor.class);
			assertThat(context).doesNotHaveBean(BalpAuditEventSink.class);
			assertThat(context).doesNotHaveBean(BalpAuditContextServices.class);
		});
	}

	@Test
	void createsTheInterceptorWhenEnabledAndListed() {
		enabled(runner(FhirContext.forR4Cached(), listing())).run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).hasSingleBean(BalpCaptureInterceptor.class);
			assertThat(context).hasSingleBean(BalpAuditEventSink.class);
			assertThat(context).hasSingleBean(BalpAuditContextServices.class);
		});
	}

	@Test
	void refusesToStartWhenEnabledButNotListed() {
		enabled(runner(FhirContext.forR4Cached(), new AppProperties()))
				.run(context -> assertFailure(context.getStartupFailure(), "does not list " + INTERCEPTOR));
	}

	@Test
	void refusesToStartOnAServerThatIsNotR4() {
		enabled(runner(FhirContext.forR5Cached(), listing()))
				.run(context -> assertFailure(context.getStartupFailure(), "supports only R4"));
	}

	@Test
	void refusesToStartInPatientIdPartitioningMode() {
		AppProperties appProperties = listing();
		AppProperties.Partitioning partitioning = new AppProperties.Partitioning();
		partitioning.setPatient_id_partitioning_mode(true);
		appProperties.setPartitioning(partitioning);

		enabled(runner(FhirContext.forR4Cached(), appProperties))
				.run(context -> assertFailure(context.getStartupFailure(), "patient-id partitioning mode"));
	}

	@Test
	void refusesToStartWithoutAServerIdentity() {
		runner(FhirContext.forR4Cached(), listing())
				.withPropertyValues("hapi.fhir.audit.enabled=true", "hapi.fhir.audit.server_identity=  ")
				.run(context -> assertFailure(context.getStartupFailure(), "server_identity is not set"));
	}

	private static ApplicationContextRunner runner(FhirContext theFhirContext, AppProperties theAppProperties) {
		return new ApplicationContextRunner()
				.withUserConfiguration(BalpAuditConfig.class)
				.withBean(FhirContext.class, () -> theFhirContext)
				.withBean(AppProperties.class, () -> theAppProperties)
				.withBean(DaoRegistry.class, () -> mock(DaoRegistry.class))
				.withBean(IHapiTransactionService.class, () -> mock(IHapiTransactionService.class))
				.withBean(ISearchCacheSvc.class, () -> mock(ISearchCacheSvc.class));
	}

	private static ApplicationContextRunner enabled(ApplicationContextRunner theRunner) {
		return theRunner.withPropertyValues(
				"hapi.fhir.audit.enabled=true", "hapi.fhir.audit.server_identity=hapi-fhir-r4-test");
	}

	private static AppProperties listing() {
		AppProperties appProperties = new AppProperties();
		appProperties.getCustomInterceptorClasses().add(INTERCEPTOR);
		return appProperties;
	}

	private static void assertFailure(Throwable theFailure, String theMessage) {
		assertThat(theFailure).isNotNull();
		assertThat(ExceptionUtils.getRootCause(theFailure))
				.isInstanceOf(ConfigurationException.class)
				.hasMessageContaining(theMessage);
	}
}
