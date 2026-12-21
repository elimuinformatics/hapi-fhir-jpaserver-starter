package ca.uhn.fhir.jpa.starter.audit.balp;

import ca.uhn.fhir.rest.api.server.RequestDetails;

/**
 * Holds, for the sink, the request whose BALP event is being recorded.
 *
 * <p>HAPI's {@code IBalpAuditEventSink.recordAuditEvent} receives only the event, but the sink needs the
 * request's tenant, target type and acting identity. {@link BalpCaptureInterceptor} binds the request a
 * capture hook receives just before that hook runs and clears it just after, so the sink sees exactly that
 * request, on whichever thread runs the hook.
 *
 * <p>For a GET entry of a transaction or batch, that request is the entry's {@code ServletSubRequestDetails}.
 * It has the entry's own target type and paging parameters, and the client's tenant. Its user data is
 * the client's, so it also has the acting identity. HAPI runs a batch's GET entries on a worker pool, which
 * is why the binding lasts one hook and not one request.
 */
final class BalpRequestContext {

	private static final ThreadLocal<RequestDetails> CURRENT = new ThreadLocal<>();

	private BalpRequestContext() {}

	static void bind(RequestDetails theRequest) {
		CURRENT.set(theRequest);
	}

	/** The request whose capture hook is running on this thread, or null outside one. */
	static RequestDetails current() {
		return CURRENT.get();
	}

	static void clear() {
		CURRENT.remove();
	}
}
