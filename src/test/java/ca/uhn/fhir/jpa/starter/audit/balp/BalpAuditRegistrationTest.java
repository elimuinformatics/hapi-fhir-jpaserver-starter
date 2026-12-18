package ca.uhn.fhir.jpa.starter.audit.balp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.dao.tx.IHapiTransactionService;
import ca.uhn.fhir.jpa.search.cache.ISearchCacheSvc;
import ca.uhn.fhir.jpa.starter.AppProperties;
import ca.uhn.fhir.rest.server.RestfulServer;
import ca.uhn.fhir.storage.interceptor.balp.BalpAuditCaptureInterceptor;

class BalpAuditRegistrationTest {

	private final RestfulServer myServer = mock(RestfulServer.class);
	private final DaoRegistry myDaoRegistry = mock(DaoRegistry.class);

	@Test
	@SuppressWarnings("unchecked")
	void registersNothingByDefault() {
		Supplier<IHapiTransactionService> transactionService = mock(Supplier.class);
		Supplier<ISearchCacheSvc> searchCacheSvc = mock(Supplier.class);

		assertFalse(BalpAuditRegistration.registerIfEnabled(
				myServer, new AppProperties(), myDaoRegistry, transactionService, searchCacheSvc));

		verify(myServer, never()).registerInterceptor(any());
		verify(transactionService, never()).get();
		verify(searchCacheSvc, never()).get();
	}

	@Test
	void registersTheCaptureInterceptorWhenEnabled() {
		when(myServer.getFhirContext()).thenReturn(FhirContext.forR4Cached());

		assertTrue(register(enabled()));

		verify(myServer).registerInterceptor(any(BalpAuditCaptureInterceptor.class));
	}

	@Test
	void registersNothingOnAServerThatIsNotR4() {
		when(myServer.getFhirContext()).thenReturn(FhirContext.forR5Cached());

		assertFalse(register(enabled()));

		verify(myServer, never()).registerInterceptor(any());
	}

	@Test
	void registersNothingInPatientIdPartitioningMode() {
		when(myServer.getFhirContext()).thenReturn(FhirContext.forR4Cached());
		AppProperties appProperties = enabled();
		AppProperties.Partitioning partitioning = new AppProperties.Partitioning();
		partitioning.setPatient_id_partitioning_mode(true);
		appProperties.setPartitioning(partitioning);

		assertFalse(register(appProperties));

		verify(myServer, never()).registerInterceptor(any());
	}

	@Test
	void registersNothingWithoutAServerIdentity() {
		when(myServer.getFhirContext()).thenReturn(FhirContext.forR4Cached());
		AppProperties appProperties = enabled();
		appProperties.getAudit().setServer_identity("  ");

		assertFalse(register(appProperties));

		verify(myServer, never()).registerInterceptor(any());
	}

	private boolean register(AppProperties theAppProperties) {
		return BalpAuditRegistration.registerIfEnabled(
				myServer,
				theAppProperties,
				myDaoRegistry,
				() -> mock(IHapiTransactionService.class),
				() -> mock(ISearchCacheSvc.class));
	}

	private static AppProperties enabled() {
		AppProperties appProperties = new AppProperties();
		appProperties.getAudit().setEnabled(true);
		appProperties.getAudit().setServer_identity("hapi-fhir-r4-test");
		return appProperties;
	}
}
