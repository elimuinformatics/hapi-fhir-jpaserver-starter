package ca.uhn.fhir.jpa.starter.audit.balp;

import ca.uhn.fhir.interceptor.api.Hook;
import ca.uhn.fhir.interceptor.api.Pointcut;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.storage.interceptor.balp.BalpAuditCaptureInterceptor;
import ca.uhn.fhir.storage.interceptor.balp.IBalpAuditContextServices;
import ca.uhn.fhir.storage.interceptor.balp.IBalpAuditEventSink;

/**
 * HAPI's BALP capture interceptor, plus hooks that hold each capture hook's request for
 * {@link BalpAuditEventSink}.
 *
 * <p>Enable it by listing this class in {@code hapi.fhir.custom-interceptor-classes} on a server where
 * {@code hapi.fhir.audit.enabled} is true. The starter then registers the bean that {@link BalpAuditConfig}
 * builds on the server, not on the global interceptor service: the capture hooks expect a servlet
 * request, and the sink's own writes, which use a system request, then never reach them. This class has
 * no no-argument constructor, so listing it on a server where the flag is false fails startup.
 *
 * <p>HAPI runs the hooks of one pointcut in {@link Hook#order()} order, and the inherited capture hooks
 * use the default order. So on each capture pointcut the bind hook runs before HAPI's hook and the release
 * hook after it. If a capture hook throws, the release hook is skipped. On the request thread,
 * {@code SERVER_PROCESSING_COMPLETED} then clears the request. On a batch worker, the next bind replaces
 * it before any event is recorded.
 */
public class BalpCaptureInterceptor extends BalpAuditCaptureInterceptor {

	// Not Integer.MIN_VALUE and MAX_VALUE: HAPI 8.0.0 compares orders by subtracting them, which overflows.
	private static final int BIND = -1_000_000;
	private static final int RELEASE = 1_000_000;

	public BalpCaptureInterceptor(IBalpAuditEventSink theAuditEventSink, IBalpAuditContextServices theContextServices) {
		super(theAuditEventSink, theContextServices);
	}

	@Hook(value = Pointcut.STORAGE_PRECOMMIT_RESOURCE_CREATED, order = BIND)
	public void bindForCreate(RequestDetails theRequestDetails) {
		BalpRequestContext.bind(theRequestDetails);
	}

	@Hook(value = Pointcut.STORAGE_PRECOMMIT_RESOURCE_CREATED, order = RELEASE)
	public void releaseAfterCreate() {
		BalpRequestContext.clear();
	}

	@Hook(value = Pointcut.STORAGE_PRECOMMIT_RESOURCE_UPDATED, order = BIND)
	public void bindForUpdate(RequestDetails theRequestDetails) {
		BalpRequestContext.bind(theRequestDetails);
	}

	@Hook(value = Pointcut.STORAGE_PRECOMMIT_RESOURCE_UPDATED, order = RELEASE)
	public void releaseAfterUpdate() {
		BalpRequestContext.clear();
	}

	@Hook(value = Pointcut.STORAGE_PRECOMMIT_RESOURCE_DELETED, order = BIND)
	public void bindForDelete(RequestDetails theRequestDetails) {
		BalpRequestContext.bind(theRequestDetails);
	}

	@Hook(value = Pointcut.STORAGE_PRECOMMIT_RESOURCE_DELETED, order = RELEASE)
	public void releaseAfterDelete() {
		BalpRequestContext.clear();
	}

	@Hook(value = Pointcut.STORAGE_PRESHOW_RESOURCES, order = BIND)
	public void bindForShow(RequestDetails theRequestDetails) {
		BalpRequestContext.bind(theRequestDetails);
	}

	@Hook(value = Pointcut.STORAGE_PRESHOW_RESOURCES, order = RELEASE)
	public void releaseAfterShow() {
		BalpRequestContext.clear();
	}

	@Hook(Pointcut.SERVER_PROCESSING_COMPLETED)
	public void releaseAfterRequest() {
		BalpRequestContext.clear();
	}
}
