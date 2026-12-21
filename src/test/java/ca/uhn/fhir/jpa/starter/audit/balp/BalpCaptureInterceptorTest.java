package ca.uhn.fhir.jpa.starter.audit.balp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import ca.uhn.fhir.interceptor.api.Hook;
import ca.uhn.fhir.interceptor.api.HookParams;
import ca.uhn.fhir.interceptor.api.Pointcut;
import ca.uhn.fhir.interceptor.executor.InterceptorService;
import ca.uhn.fhir.rest.api.RestOperationTypeEnum;
import ca.uhn.fhir.rest.api.server.IPreResourceShowDetails;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.server.servlet.ServletRequestDetails;
import ca.uhn.fhir.rest.server.servlet.ServletSubRequestDetails;
import ca.uhn.fhir.storage.interceptor.balp.IBalpAuditContextServices;
import ca.uhn.fhir.storage.interceptor.balp.IBalpAuditEventSink;

/**
 * The probe hook runs at the default order, as HAPI's capture hooks do, and records the request the sink
 * would see. The requests use an operation that HAPI's own show hook ignores, so only the probe acts.
 */
class BalpCaptureInterceptorTest {

	private final InterceptorService myInterceptorService = new InterceptorService();
	private final Probe myProbe = new Probe();

	BalpCaptureInterceptorTest() {
		myInterceptorService.registerInterceptor(
				new BalpCaptureInterceptor(mock(IBalpAuditEventSink.class), mock(IBalpAuditContextServices.class)));
		myInterceptorService.registerInterceptor(myProbe);
	}

	@AfterEach
	void tearDown() {
		BalpRequestContext.clear();
	}

	@Test
	void registersTheInheritedCaptureHooksAndItsOwn() {
		assertTrue(myInterceptorService.hasHooks(Pointcut.STORAGE_PRECOMMIT_RESOURCE_CREATED));
		assertTrue(myInterceptorService.hasHooks(Pointcut.STORAGE_PRECOMMIT_RESOURCE_UPDATED));
		assertTrue(myInterceptorService.hasHooks(Pointcut.STORAGE_PRECOMMIT_RESOURCE_DELETED));
		assertTrue(myInterceptorService.hasHooks(Pointcut.STORAGE_PRESHOW_RESOURCES));
		assertTrue(myInterceptorService.hasHooks(Pointcut.SERVER_PROCESSING_COMPLETED));
	}

	@Test
	void aCaptureHookSeesItsRequest_andNothingIsLeftAfterIt() {
		ServletRequestDetails request = request("TENANT-A");

		show(request);

		assertEquals(List.of(request), myProbe.mySeen);
		assertNull(BalpRequestContext.current());
	}

	@Test
	void aTransactionEntrySeesItsOwnSubRequest() {
		ServletSubRequestDetails entry = entryOf(request("TENANT-A"));

		show(entry);

		assertSame(entry, myProbe.mySeen.get(0));
	}

	@Test
	void aReusedWorkerSeesOnlyTheRequestItIsHandling() throws Exception {
		ServletSubRequestDetails entryOfA = entryOf(request("TENANT-A"));
		ServletSubRequestDetails entryOfB = entryOf(request("TENANT-B"));
		ExecutorService worker = Executors.newSingleThreadExecutor();
		try {
			worker.submit(() -> show(entryOfA)).get();
			RequestDetails leftOnTheWorker = worker.submit(BalpRequestContext::current).get();
			worker.submit(() -> show(entryOfB)).get();

			assertNull(leftOnTheWorker);
			assertEquals(List.of(entryOfA, entryOfB), myProbe.mySeen);
			assertEquals("TENANT-B", myProbe.mySeen.get(1).getTenantId());
		} finally {
			worker.shutdownNow();
		}
	}

	@Test
	void processingCompletedClearsARequestThatAFailedHookLeft() {
		ServletRequestDetails request = request("TENANT-A");
		BalpRequestContext.bind(request);

		myInterceptorService.callHooks(
				Pointcut.SERVER_PROCESSING_COMPLETED,
				new HookParams()
						.add(RequestDetails.class, request)
						.add(ServletRequestDetails.class, request));

		assertNull(BalpRequestContext.current());
	}

	private static ServletRequestDetails request(String theTenant) {
		ServletRequestDetails request = new ServletRequestDetails();
		request.setServletRequest(new MockHttpServletRequest());
		request.setTenantId(theTenant);
		request.setRestOperationType(RestOperationTypeEnum.METADATA);
		return request;
	}

	/** A sub-request as HAPI builds it for a bundle entry: it takes the client's tenant. */
	private static ServletSubRequestDetails entryOf(ServletRequestDetails theClient) {
		ServletSubRequestDetails entry = new ServletSubRequestDetails(theClient);
		entry.setTenantId(theClient.getTenantId());
		entry.setRestOperationType(RestOperationTypeEnum.METADATA);
		return entry;
	}

	private void show(ServletRequestDetails theRequest) {
		myInterceptorService.callHooks(
				Pointcut.STORAGE_PRESHOW_RESOURCES,
				new HookParams()
						.add(IPreResourceShowDetails.class, mock(IPreResourceShowDetails.class))
						.add(RequestDetails.class, theRequest)
						.add(ServletRequestDetails.class, theRequest));
	}

	public static class Probe {
		private final List<RequestDetails> mySeen = new ArrayList<>();

		@Hook(Pointcut.STORAGE_PRESHOW_RESOURCES)
		public void record(RequestDetails theRequestDetails) {
			mySeen.add(BalpRequestContext.current());
		}
	}
}
