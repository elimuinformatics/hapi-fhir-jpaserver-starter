package ca.uhn.fhir.jpa.starter.audit.balp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

import org.hl7.fhir.r4.model.AuditEvent;
import org.hl7.fhir.r4.model.AuditEvent.AuditEventEntityComponent;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Reference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.api.dao.IFhirResourceDao;
import ca.uhn.fhir.jpa.dao.tx.IHapiTransactionService;
import ca.uhn.fhir.jpa.dao.tx.IHapiTransactionService.IExecutionBuilder;
import ca.uhn.fhir.jpa.entity.Search;
import ca.uhn.fhir.jpa.search.cache.ISearchCacheSvc;
import ca.uhn.fhir.jpa.starter.identity.ActingIdentity;
import ca.uhn.fhir.jpa.starter.identity.ActingIdentityResolver;
import ca.uhn.fhir.rest.api.RestOperationTypeEnum;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException;
import ca.uhn.fhir.rest.server.servlet.ServletRequestDetails;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.interfaces.DecodedJWT;

class BalpAuditEventSinkTest {

	private static final String TENANT = "TENANT-A";

	private IFhirResourceDao<AuditEvent> myDao;
	private IExecutionBuilder myBuilder;
	private BalpAuditEventSink mySink;
	private ISearchCacheSvc mySearchCacheSvc;
	private final BalpAuditContextServices myContextServices = new BalpAuditContextServices();

	private Logger myLogger;
	private ListAppender<ILoggingEvent> myAppender;

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() throws Exception {
		myDao = mock(IFhirResourceDao.class);
		DaoRegistry daoRegistry = mock(DaoRegistry.class);
		when(daoRegistry.getResourceDao(AuditEvent.class)).thenReturn(myDao);

		myBuilder = mock(IExecutionBuilder.class, RETURNS_SELF);
		when(myBuilder.execute(any(Callable.class)))
				.thenAnswer(invocation -> ((Callable<?>) invocation.getArgument(0)).call());
		IHapiTransactionService transactionService = mock(IHapiTransactionService.class);
		when(transactionService.withRequest(any())).thenReturn(myBuilder);

		mySearchCacheSvc = mock(ISearchCacheSvc.class);
		mySink = new BalpAuditEventSink(daoRegistry, transactionService, mySearchCacheSvc);

		myLogger = (Logger) LoggerFactory.getLogger(BalpAuditEventSink.class);
		myAppender = new ListAppender<>();
		myAppender.start();
		myLogger.addAppender(myAppender);
	}

	@AfterEach
	void tearDown() {
		myLogger.detachAppender(myAppender);
		// Leave nothing behind for the next test on this thread.
		BalpRequestContext.take();
	}

	@Test
	void storesTheEventInTheRequestPartitionAsAnInternalWrite() {
		record(request("Observation", TENANT), event("read", "Observation/1"));

		SystemRequestDetails written = capturedWriteRequest();
		assertEquals(TENANT, written.getRequestPartitionId().getFirstPartitionNameOrNull());
		assertEquals(Boolean.TRUE, written.getUserData().get(BalpAuditEventSink.INTERNAL_WRITE));
		verify(myBuilder).withPropagation(Propagation.REQUIRES_NEW);
	}

	@Test
	void storesInTheDefaultPartitionWhenTheServerIsNotPartitioned() {
		record(request("Observation", null), event("read", "Observation/1"));

		assertNull(capturedWriteRequest().getRequestPartitionId());
	}

	@Test
	void skipsRequestsWhoseTargetIsAuditEvent() {
		record(request("AuditEvent", TENANT), event("search-type", null));

		verify(myDao, never()).create(any(), any(RequestDetails.class));
	}

	@Test
	void skipsEventsAboutAnAuditEventWrittenInATransactionBundle() {
		record(request(null, TENANT), event("create", "https://fhir.example/baseR4/TENANT-A/AuditEvent/42"));

		verify(myDao, never()).create(any(), any(RequestDetails.class));
	}

	@Test
	void skipsLaterPagesOfAnAuditEventSearch() {
		storedSearch("search-1", "AuditEvent");

		record(pageRequest("search-1"), event("search-type", "https://fhir.example/baseR4/TENANT-A/Patient/7"));

		verify(myDao, never()).create(any(), any(RequestDetails.class));
	}

	@Test
	void storesLaterPagesOfASearchOnAnotherType() {
		storedSearch("search-2", "Observation");

		record(pageRequest("search-2"), event("search-type", "https://fhir.example/baseR4/TENANT-A/Patient/7"));

		capturedEvent();
	}

	@Test
	void skipsTheSinksOwnWrites() {
		RequestDetails request = request("Observation", TENANT);
		request.getUserData().put(BalpAuditEventSink.INTERNAL_WRITE, Boolean.TRUE);

		record(request, event("create", "Observation/1"));

		verify(myDao, never()).create(any(), any(RequestDetails.class));
	}

	@Test
	void removesTheSearchUrlFromQueryEvents() {
		AuditEvent event = event("search-type", null);
		AuditEventEntityComponent query = event.addEntity();
		query.getRole().setSystem("http://terminology.hl7.org/CodeSystem/object-role").setCode("24");
		query.setDescription("GET http://fhir/Patient?name=Smith&birthdate=1970-01-01");
		query.setQuery("Patient?name=Smith".getBytes());

		record(request("Patient", TENANT), event);

		AuditEvent written = capturedEvent();
		AuditEventEntityComponent writtenQuery = written.getEntity().get(0);
		assertFalse(writtenQuery.hasDescription());
		assertFalse(writtenQuery.hasQuery());
		assertEquals("24", writtenQuery.getRole().getCode());
	}

	@Test
	void failsOpenAndLogsNoResourceContentWhenTheDaoThrows() {
		when(myDao.create(any(), any(RequestDetails.class)))
				.thenThrow(new ResourceNotFoundException("HAPI-1094: Resource Patient/secret-123 not found"));

		record(request("Observation", TENANT), event("create", "Observation/1"));

		ILoggingEvent logged = onlyErrorLogged();
		String message = logged.getFormattedMessage();
		assertTrue(message.contains("HAPI-1094"), message);
		assertTrue(message.contains(TENANT), message);
		assertFalse(message.contains("secret-123"), message);
		assertNull(logged.getThrowableProxy());
	}

	@Test
	void dropsAndLogsAnEventWithNoRequestContext() {
		mySink.recordAuditEvent(event("read", "Observation/1"));

		verify(myDao, never()).create(any(), any(RequestDetails.class));
		assertEquals(Level.ERROR, onlyErrorLogged().getLevel());
	}

	@Test
	void writesAfterTheClientsTransactionCommits() {
		TransactionSynchronizationManager.initSynchronization();
		try {
			record(request("Observation", TENANT), event("create", "Observation/1"));
			verify(myDao, never()).create(any(), any(RequestDetails.class));

			List<TransactionSynchronization> synchronizations = TransactionSynchronizationManager.getSynchronizations();
			assertEquals(1, synchronizations.size());
			synchronizations.get(0).afterCommit();
		} finally {
			TransactionSynchronizationManager.clearSynchronization();
		}

		verify(myDao).create(any(AuditEvent.class), any(RequestDetails.class));
	}

	@Test
	void failsOpenWhenTheDeferredWriteThrows() {
		when(myDao.create(any(), any(RequestDetails.class))).thenThrow(new IllegalStateException("boom"));
		TransactionSynchronizationManager.initSynchronization();
		try {
			record(request("Observation", TENANT), event("create", "Observation/1"));
			TransactionSynchronizationManager.getSynchronizations().get(0).afterCommit();
		} finally {
			TransactionSynchronizationManager.clearSynchronization();
		}

		assertEquals(Level.ERROR, onlyErrorLogged().getLevel());
	}

	@Test
	void recordsNoNetworkAddress() {
		assertNull(myContextServices.getNetworkAddress(request("Patient", TENANT)));
	}

	@Test
	void referencesResourcesAbsolutelyWithoutTheVersion() {
		RequestDetails request = mock(RequestDetails.class);
		when(request.getFhirServerBase()).thenReturn("https://fhir.example/baseR4/TENANT-A");
		IdType id = new IdType("Patient", "123", "4");

		assertEquals("https://fhir.example/baseR4/TENANT-A/Patient/123",
				myContextServices.massageResourceIdForStorage(request, null, id));
	}

	@Test
	void referencesThePatientAgentAbsolutely() {
		DecodedJWT token = JWT.decode(JWT.create()
				.withClaim("azp", "engage")
				.withClaim("patient", "456")
				.sign(Algorithm.none()));
		RequestDetails request = mock(RequestDetails.class);
		when(request.getFhirServerBase()).thenReturn("https://fhir.example/baseR4/TENANT-A");
		when(request.getUserData()).thenReturn(Map.of(
				ActingIdentity.USER_DATA_KEY, ActingIdentityResolver.resolve(token, null, List.of())));

		assertEquals("https://fhir.example/baseR4/TENANT-A/Patient/456",
				myContextServices.getAgentUserWho(request).getReference());
	}

	/** Mimics BalpAuditCaptureInterceptor: the client agent is resolved, then the event is recorded. */
	private void record(RequestDetails theRequest, AuditEvent theEvent) {
		myContextServices.getAgentClientWho(theRequest);
		mySink.recordAuditEvent(theEvent);
	}

	private static RequestDetails request(String theResourceName, String theTenant) {
		ServletRequestDetails request = new ServletRequestDetails();
		request.setResourceName(theResourceName);
		request.setTenantId(theTenant);
		return request;
	}

	private static RequestDetails pageRequest(String theSearchId) {
		ServletRequestDetails request = new ServletRequestDetails();
		request.setRestOperationType(RestOperationTypeEnum.GET_PAGE);
		request.setParameters(Map.of("_getpages", new String[] {theSearchId}));
		request.setTenantId(TENANT);
		return request;
	}

	private void storedSearch(String theSearchId, String theResourceType) {
		Search search = new Search();
		search.setUuid(theSearchId);
		search.setResourceType(theResourceType);
		when(mySearchCacheSvc.fetchByUuid(eq(theSearchId), any()))
				.thenReturn(Optional.of(search));
	}

	private static AuditEvent event(String theSubtype, String theWhat) {
		AuditEvent event = new AuditEvent();
		event.addSubtype().setSystem("http://hl7.org/fhir/restful-interaction").setCode(theSubtype);
		if (theWhat != null) {
			event.addEntity().setWhat(new Reference(theWhat));
		}
		return event;
	}

	private SystemRequestDetails capturedWriteRequest() {
		ArgumentCaptor<RequestDetails> captor = ArgumentCaptor.forClass(RequestDetails.class);
		verify(myDao).create(any(AuditEvent.class), captor.capture());
		return (SystemRequestDetails) captor.getValue();
	}

	private AuditEvent capturedEvent() {
		ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
		verify(myDao).create(captor.capture(), any(RequestDetails.class));
		return captor.getValue();
	}

	private ILoggingEvent onlyErrorLogged() {
		List<ILoggingEvent> errors = myAppender.list.stream()
				.filter(e -> e.getLevel() == Level.ERROR)
				.toList();
		assertEquals(1, errors.size(), errors.toString());
		return errors.get(0);
	}
}
