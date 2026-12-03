package ca.uhn.fhir.jpa.starter.audit.balp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import ca.uhn.fhir.interceptor.api.IInterceptorService;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.dao.tx.IHapiTransactionService;
import ca.uhn.fhir.jpa.starter.AppProperties;
import ca.uhn.fhir.rest.server.RestfulServer;
import ca.uhn.fhir.storage.interceptor.balp.BalpAuditCaptureInterceptor;
import jakarta.persistence.EntityManager;

class BalpAuditRegistrationTest {

	private final RestfulServer myServer = mock(RestfulServer.class);
	private final DaoRegistry myDaoRegistry = mock(DaoRegistry.class);
	private final IInterceptorService myInterceptorService = mock(IInterceptorService.class);

	@Test
	@SuppressWarnings("unchecked")
	void registersNothingByDefault() {
		Supplier<IHapiTransactionService> transactionService = mock(Supplier.class);
		Supplier<IInterceptorService> interceptorService = mock(Supplier.class);
		Supplier<EntityManager> entityManager = mock(Supplier.class);

		assertFalse(BalpAuditRegistration.registerIfEnabled(
				myServer, new AppProperties(), myDaoRegistry, transactionService, interceptorService, entityManager));

		verify(myServer, never()).registerInterceptor(any());
		verify(transactionService, never()).get();
		verify(interceptorService, never()).get();
		verify(entityManager, never()).get();
	}

	@Test
	void registersTheCaptureAndDeleteConflictInterceptorsWhenEnabled() {
		AppProperties appProperties = new AppProperties();
		appProperties.getBalp().setEnabled(true);

		assertTrue(BalpAuditRegistration.registerIfEnabled(
				myServer,
				appProperties,
				myDaoRegistry,
				() -> mock(IHapiTransactionService.class),
				() -> myInterceptorService,
				() -> mock(EntityManager.class)));

		verify(myServer).registerInterceptor(any(BalpAuditCaptureInterceptor.class));
		verify(myInterceptorService).registerInterceptor(any(AuditEventDeleteConflictInterceptor.class));
	}
}
