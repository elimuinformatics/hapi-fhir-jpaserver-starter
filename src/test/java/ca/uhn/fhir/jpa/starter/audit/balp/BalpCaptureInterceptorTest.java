package ca.uhn.fhir.jpa.starter.audit.balp;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import ca.uhn.fhir.interceptor.api.HookParams;
import ca.uhn.fhir.interceptor.api.Pointcut;
import ca.uhn.fhir.interceptor.executor.InterceptorService;
import ca.uhn.fhir.rest.api.RestOperationTypeEnum;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.server.servlet.ServletRequestDetails;
import ca.uhn.fhir.rest.server.servlet.ServletSubRequestDetails;
import ca.uhn.fhir.storage.interceptor.balp.IBalpAuditContextServices;
import ca.uhn.fhir.storage.interceptor.balp.IBalpAuditEventSink;

class BalpCaptureInterceptorTest {

	private final InterceptorService myInterceptorService = new InterceptorService();

	BalpCaptureInterceptorTest() {
		myInterceptorService.registerInterceptor(
				new BalpCaptureInterceptor(mock(IBalpAuditEventSink.class), mock(IBalpAuditContextServices.class)));
	}

	@AfterEach
	void tearDown() {
		BalpRequestContext.clear();
	}

	@Test
	void registersTheInheritedCaptureHooksAndItsOwn() {
		assertTrue(myInterceptorService.hasHooks(Pointcut.STORAGE_PRECOMMIT_RESOURCE_CREATED));
		assertTrue(myInterceptorService.hasHooks(Pointcut.STORAGE_PRESHOW_RESOURCES));
		assertTrue(myInterceptorService.hasHooks(Pointcut.SERVER_INCOMING_REQUEST_PRE_HANDLED));
		assertTrue(myInterceptorService.hasHooks(Pointcut.SERVER_PROCESSING_COMPLETED));
	}

	@Test
	void holdsTheRequestUntilProcessingCompletes() {
		ServletRequestDetails request = new ServletRequestDetails();

		preHandled(request);
		assertSame(request, BalpRequestContext.current());

		completed(request);
		assertNull(BalpRequestContext.current());
	}

	@Test
	void keepsTheClientRequestWhileATransactionEntryIsHandled() {
		ServletRequestDetails request = new ServletRequestDetails();
		request.setServletRequest(new MockHttpServletRequest());
		preHandled(request);

		preHandled(new ServletSubRequestDetails(request));

		assertSame(request, BalpRequestContext.current());
	}

	@Test
	void aNewRequestReplacesOneLeftOnTheThread() {
		preHandled(new ServletRequestDetails());
		ServletRequestDetails next = new ServletRequestDetails();

		preHandled(next);

		assertSame(next, BalpRequestContext.current());
	}

	private void preHandled(ServletRequestDetails theRequest) {
		myInterceptorService.callHooks(
				Pointcut.SERVER_INCOMING_REQUEST_PRE_HANDLED,
				new HookParams()
						.add(RequestDetails.class, theRequest)
						.add(ServletRequestDetails.class, theRequest)
						.add(RestOperationTypeEnum.class, RestOperationTypeEnum.READ));
	}

	private void completed(ServletRequestDetails theRequest) {
		myInterceptorService.callHooks(
				Pointcut.SERVER_PROCESSING_COMPLETED,
				new HookParams()
						.add(RequestDetails.class, theRequest)
						.add(ServletRequestDetails.class, theRequest));
	}
}
