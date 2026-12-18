package ca.uhn.fhir.jpa.starter.audit.balp;

import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.server.servlet.ServletSubRequestDetails;

/**
 * Holds the client's request for the sink while the server handles it.
 *
 * <p>HAPI's {@code IBalpAuditEventSink.recordAuditEvent} receives only the event, but the sink needs the
 * request's tenant, target type and acting identity. {@link BalpCaptureInterceptor} enters the request
 * when it is about to be handled and clears it when processing completes. HAPI 8.0.0 fires the completion
 * hook in a {@code finally} block of {@code RestfulServer.handleRequest}, so nothing outlives the request
 * on a pooled thread.
 *
 * <p>The pre-handled hook also fires for each GET entry of a transaction or batch, with a
 * {@link ServletSubRequestDetails}, but the completion hook does not. A sub-request therefore never
 * replaces the client's request: the tenant is the same, and the acting identity is on the client's
 * request.
 */
final class BalpRequestContext {

	private static final ThreadLocal<RequestDetails> CURRENT = new ThreadLocal<>();

	private BalpRequestContext() {}

	static void enter(RequestDetails theRequest) {
		if (theRequest instanceof ServletSubRequestDetails && CURRENT.get() != null) {
			return;
		}
		CURRENT.set(theRequest);
	}

	/** The request being handled on this thread, or null outside one. */
	static RequestDetails current() {
		return CURRENT.get();
	}

	static void clear() {
		CURRENT.remove();
	}
}
