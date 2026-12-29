package ca.uhn.fhir.jpa.starter.audit.balp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.hl7.fhir.instance.model.api.IBaseResource;
import org.hl7.fhir.r4.model.AuditEvent;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.web.MockHttpServletRequest;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.interceptor.api.Hook;
import ca.uhn.fhir.interceptor.api.HookParams;
import ca.uhn.fhir.interceptor.api.Pointcut;
import ca.uhn.fhir.interceptor.executor.InterceptorService;
import ca.uhn.fhir.rest.api.InterceptorInvocationTimingEnum;
import ca.uhn.fhir.rest.api.RestOperationTypeEnum;
import ca.uhn.fhir.rest.api.server.IPreResourceShowDetails;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.api.server.SimplePreResourceShowDetails;
import ca.uhn.fhir.rest.api.server.storage.TransactionDetails;
import ca.uhn.fhir.rest.server.RestfulServer;
import ca.uhn.fhir.rest.server.servlet.ServletRequestDetails;
import ca.uhn.fhir.rest.server.servlet.ServletSubRequestDetails;

/**
 * The probe hook runs at the default order, as HAPI's capture hooks do, and records the request the sink
 * would see. The probe's requests use an operation that HAPI's own show hook ignores, so only the probe
 * acts. The inherited-hook tests use operations HAPI audits, and check the sink instead.
 */
class BalpCaptureInterceptorTest {

	private final InterceptorService myInterceptorService = new InterceptorService();
	private final Probe myProbe = new Probe();
	private final List<AuditEvent> myRecorded = new ArrayList<>();
	private final List<RequestDetails> mySeenBySink = new ArrayList<>();

	BalpCaptureInterceptorTest() {
		myInterceptorService.registerInterceptor(new BalpCaptureInterceptor(
				event -> {
					myRecorded.add(event);
					mySeenBySink.add(BalpRequestContext.current());
				},
				new BalpAuditContextServices()));
		myInterceptorService.registerInterceptor(myProbe);
	}

	@AfterEach
	void tearDown() {
		BalpRequestContext.clear();
	}

	@Test
	void theInheritedReadHookRecordsAnEventForItsRequest() {
		ServletRequestDetails request = auditedRequest(RestOperationTypeEnum.READ);

		show(request, new SimplePreResourceShowDetails(patient()));

		assertRecordedOnce(AuditEvent.AuditEventAction.R, request);
	}

	@ParameterizedTest
	@EnumSource(
			value = Pointcut.class,
			names = {
				"STORAGE_PRECOMMIT_RESOURCE_CREATED",
				"STORAGE_PRECOMMIT_RESOURCE_UPDATED",
				"STORAGE_PRECOMMIT_RESOURCE_DELETED"
			})
	void theInheritedWriteHooksRecordAnEventForTheirRequest(Pointcut thePointcut) {
		RestOperationTypeEnum operation = RestOperationTypeEnum.CREATE;
		AuditEvent.AuditEventAction action = AuditEvent.AuditEventAction.C;
		if (thePointcut == Pointcut.STORAGE_PRECOMMIT_RESOURCE_UPDATED) {
			operation = RestOperationTypeEnum.UPDATE;
			action = AuditEvent.AuditEventAction.U;
		} else if (thePointcut == Pointcut.STORAGE_PRECOMMIT_RESOURCE_DELETED) {
			operation = RestOperationTypeEnum.DELETE;
			action = AuditEvent.AuditEventAction.D;
		}
		ServletRequestDetails request = auditedRequest(operation);
		HookParams params = new HookParams();
		if (thePointcut == Pointcut.STORAGE_PRECOMMIT_RESOURCE_UPDATED) {
			params.add(IBaseResource.class, patient());
		}
		params.add(IBaseResource.class, patient())
				.add(RequestDetails.class, request)
				.add(ServletRequestDetails.class, request)
				.add(TransactionDetails.class, new TransactionDetails())
				.add(InterceptorInvocationTimingEnum.class, InterceptorInvocationTimingEnum.ACTIVE);

		myInterceptorService.callHooks(thePointcut, params);

		assertRecordedOnce(action, request);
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

	private void assertRecordedOnce(AuditEvent.AuditEventAction theAction, RequestDetails theRequest) {
		assertEquals(1, myRecorded.size());
		assertEquals(theAction, myRecorded.get(0).getAction());
		assertSame(theRequest, mySeenBySink.get(0));
		assertNull(BalpRequestContext.current());
	}

	private static Patient patient() {
		Patient patient = new Patient();
		patient.setId("Patient/123/_history/1");
		return patient;
	}

	/** A request with the server details HAPI needs to build an event. */
	private static ServletRequestDetails auditedRequest(RestOperationTypeEnum theOperation) {
		ServletRequestDetails request = request("TENANT-A");
		request.setServer(new RestfulServer(FhirContext.forR4Cached()));
		request.setFhirServerBase("https://fhir.example/baseR4/TENANT-A");
		request.setCompleteUrl("https://fhir.example/baseR4/TENANT-A/Patient/123");
		request.setRequestId("request-1");
		request.setRestOperationType(theOperation);
		return request;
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
		show(theRequest, mock(IPreResourceShowDetails.class));
	}

	private void show(ServletRequestDetails theRequest, IPreResourceShowDetails theDetails) {
		myInterceptorService.callHooks(
				Pointcut.STORAGE_PRESHOW_RESOURCES,
				new HookParams()
						.add(IPreResourceShowDetails.class, theDetails)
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
