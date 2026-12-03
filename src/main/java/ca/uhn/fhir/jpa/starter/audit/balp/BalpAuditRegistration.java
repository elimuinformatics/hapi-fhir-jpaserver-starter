package ca.uhn.fhir.jpa.starter.audit.balp;

import java.util.function.Supplier;

import ca.uhn.fhir.interceptor.api.IInterceptorService;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.dao.tx.IHapiTransactionService;
import ca.uhn.fhir.jpa.starter.AppProperties;
import ca.uhn.fhir.rest.server.RestfulServer;
import ca.uhn.fhir.storage.interceptor.balp.BalpAuditCaptureInterceptor;
import jakarta.persistence.EntityManager;

public final class BalpAuditRegistration {

	private BalpAuditRegistration() {}

	/**
	 * Registers BALP capture when {@code hapi.fhir.balp.enabled} is true.
	 *
	 * <p>The capture interceptor is registered on the server, not on the global interceptor service: its
	 * hooks expect a servlet request, and the sink's own writes, which use a system request, then never
	 * reach it. The delete-conflict interceptor is registered globally, so a delete made with a system
	 * request is not blocked by the events either.
	 *
	 * @return whether the interceptors were registered
	 */
	public static boolean registerIfEnabled(
			RestfulServer theServer,
			AppProperties theAppProperties,
			DaoRegistry theDaoRegistry,
			Supplier<IHapiTransactionService> theTransactionService,
			Supplier<IInterceptorService> theInterceptorService,
			Supplier<EntityManager> theEntityManager) {
		if (!Boolean.TRUE.equals(theAppProperties.getBalp().getEnabled())) {
			return false;
		}
		ElimuBalpAuditEventSink sink = new ElimuBalpAuditEventSink(theDaoRegistry, theTransactionService.get());
		theServer.registerInterceptor(new BalpAuditCaptureInterceptor(sink, new ElimuBalpAuditContextServices()));
		theInterceptorService
				.get()
				.registerInterceptor(new AuditEventDeleteConflictInterceptor(theDaoRegistry, theEntityManager.get()));
		return true;
	}
}
