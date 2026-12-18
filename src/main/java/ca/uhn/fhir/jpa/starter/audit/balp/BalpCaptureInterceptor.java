package ca.uhn.fhir.jpa.starter.audit.balp;

import ca.uhn.fhir.interceptor.api.Hook;
import ca.uhn.fhir.interceptor.api.Pointcut;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.storage.interceptor.balp.BalpAuditCaptureInterceptor;
import ca.uhn.fhir.storage.interceptor.balp.IBalpAuditContextServices;
import ca.uhn.fhir.storage.interceptor.balp.IBalpAuditEventSink;

/**
 * HAPI's BALP capture interceptor, plus the hooks that hold the request for {@link BalpAuditEventSink}.
 *
 * <p>Enable it by listing this class in {@code hapi.fhir.custom-interceptor-classes} on a server where
 * {@code hapi.fhir.audit.enabled} is true. The starter then registers the bean that {@link BalpAuditConfig}
 * builds on the server, not on the global interceptor service: the capture hooks expect a servlet
 * request, and the sink's own writes, which use a system request, then never reach them. This class has
 * no no-argument constructor, so listing it on a server where the flag is false fails startup.
 */
public class BalpCaptureInterceptor extends BalpAuditCaptureInterceptor {

	public BalpCaptureInterceptor(IBalpAuditEventSink theAuditEventSink, IBalpAuditContextServices theContextServices) {
		super(theAuditEventSink, theContextServices);
	}

	@Hook(Pointcut.SERVER_INCOMING_REQUEST_PRE_HANDLED)
	public void holdBalpRequest(RequestDetails theRequestDetails) {
		BalpRequestContext.enter(theRequestDetails);
	}

	@Hook(Pointcut.SERVER_PROCESSING_COMPLETED)
	public void releaseBalpRequest(RequestDetails theRequestDetails) {
		BalpRequestContext.clear();
	}
}
