package ca.uhn.fhir.jpa.starter.audit.balp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.dao.tx.IHapiTransactionService;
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

		assertFalse(BalpAuditRegistration.registerIfEnabled(
				myServer, new AppProperties(), myDaoRegistry, transactionService));

		verify(myServer, never()).registerInterceptor(any());
		verify(transactionService, never()).get();
	}

	@Test
	void registersTheCaptureInterceptorWhenEnabled() {
		AppProperties appProperties = new AppProperties();
		appProperties.getBalp().setEnabled(true);

		assertTrue(BalpAuditRegistration.registerIfEnabled(
				myServer, appProperties, myDaoRegistry, () -> mock(IHapiTransactionService.class)));

		verify(myServer).registerInterceptor(any(BalpAuditCaptureInterceptor.class));
	}
}
