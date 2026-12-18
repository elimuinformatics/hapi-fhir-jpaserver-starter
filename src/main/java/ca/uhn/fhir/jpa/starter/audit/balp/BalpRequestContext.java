package ca.uhn.fhir.jpa.starter.audit.balp;

import ca.uhn.fhir.rest.api.server.RequestDetails;

/**
 * Carries the request that an event is being built for from the context services to the sink.
 *
 * <p>HAPI's {@code IBalpAuditEventSink.recordAuditEvent} receives only the event, but the sink needs
 * the request's tenant and target type. {@code BalpAuditCaptureInterceptor} (HAPI 8.0.0) builds each
 * event with {@code createAuditEventCommon}, which calls {@code getAgentClientWho(request)}, and then
 * hands that event to the sink synchronously on the same thread before building the next one. So the
 * context services set this holder and the sink takes and clears it.
 */
final class BalpRequestContext {

	private static final ThreadLocal<RequestDetails> CURRENT = new ThreadLocal<>();

	private BalpRequestContext() {}

	static void set(RequestDetails theRequest) {
		CURRENT.set(theRequest);
	}

	/** Returns the request recorded for the event being stored, and clears it. */
	static RequestDetails take() {
		RequestDetails request = CURRENT.get();
		CURRENT.remove();
		return request;
	}
}
