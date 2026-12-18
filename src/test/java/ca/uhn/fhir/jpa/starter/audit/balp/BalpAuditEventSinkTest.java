package ca.uhn.fhir.jpa.starter.audit.balp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

import org.hl7.fhir.r4.model.AuditEvent;
import org.hl7.fhir.r4.model.AuditEvent.AuditEventEntityComponent;
import org.hl7.fhir.r4.model.CodeableConcept;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.InstantType;
import org.hl7.fhir.r4.model.Patient;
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
import ca.uhn.fhir.model.api.ResourceMetadataKeyEnum;
import ca.uhn.fhir.rest.api.RestOperationTypeEnum;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import ca.uhn.fhir.rest.server.exceptions.InternalErrorException;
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
	private static final String BASE = "https://fhir.example/baseR4/TENANT-A";
	private static final String EHR_SYSTEM = "https://ehr.example/fhir/R4";

	private IFhirResourceDao<AuditEvent> myDao;
	private IFhirResourceDao<Patient> myPatientDao;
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
		myPatientDao = mock(IFhirResourceDao.class);
		when(daoRegistry.getResourceDao(Patient.class)).thenReturn(myPatientDao);

		myBuilder = mock(IExecutionBuilder.class, RETURNS_SELF);
		when(myBuilder.execute(any(Callable.class)))
				.thenAnswer(invocation -> ((Callable<?>) invocation.getArgument(0)).call());
		IHapiTransactionService transactionService = mock(IHapiTransactionService.class);
		when(transactionService.withRequest(any())).thenReturn(myBuilder);

		mySearchCacheSvc = mock(ISearchCacheSvc.class);
		mySink = new BalpAuditEventSink(daoRegistry, transactionService, mySearchCacheSvc, "hapi-fhir-r4-test");

		myLogger = (Logger) LoggerFactory.getLogger(BalpAuditEventSink.class);
		myAppender = new ListAppender<>();
		myAppender.start();
		myLogger.addAppender(myAppender);
	}

	@AfterEach
	void tearDown() {
		myLogger.detachAppender(myAppender);
		// Leave nothing behind for the next test on this thread.
		BalpRequestContext.clear();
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
	void storesEveryEventOfOneRequest() {
		BalpRequestContext.enter(request("Observation", TENANT));

		mySink.recordAuditEvent(event("read", "Observation/1"));
		mySink.recordAuditEvent(event("read", "Observation/2"));

		verify(myDao, times(2)).create(any(), any(RequestDetails.class));
	}

	@Test
	void dropsAnEventWithNoRequestHeld() {
		mySink.recordAuditEvent(event("read", "Observation/1"));

		verify(myDao, never()).create(any(), any(RequestDetails.class));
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
	void shapesTheEventBeforeStoringIt() {
		record(request("Observation", TENANT), event("read", "Observation/1"));

		AuditEvent written = capturedEvent();
		assertEquals("hapi-fhir-r4-test", written.getAgent().get(1).getWho().getIdentifier().getValue());
		assertEquals("hapi-fhir-r4-test", written.getSource().getObserver().getIdentifier().getValue());
		assertTrue(myAppender.list.stream().noneMatch(e -> e.getLevel() == Level.ERROR), myAppender.list.toString());
	}

	@Test
	void addsTheEhrIdToThePatientEntityFromThePatientInTheRequestPartition() {
		when(myPatientDao.read(any(IdType.class), any(RequestDetails.class), eq(true)))
				.thenReturn(patient("7", "1", "ehr-9"));

		record(requestOnBase("Patient", TENANT), patientEvent("read", BASE + "/Patient/7"));

		Identifier identifier = patientEntity(capturedEvent()).getWhat().getIdentifier();
		assertEquals(EHR_SYSTEM, identifier.getSystem());
		assertEquals("ehr-9", identifier.getValue());
		assertFalse(identifier.hasType(), "only system and value, as audit-api writes");
		ArgumentCaptor<RequestDetails> lookup = ArgumentCaptor.forClass(RequestDetails.class);
		verify(myPatientDao).read(argThat(id -> "7".equals(id.getIdPart())), lookup.capture(), eq(true));
		assertEquals(TENANT, ((SystemRequestDetails) lookup.getValue()).getRequestPartitionId().getFirstPartitionNameOrNull());
	}

	@Test
	void keepsOnlyTheReferenceWhenThePatientHasNoEhrId() {
		when(myPatientDao.read(any(IdType.class), any(RequestDetails.class), eq(true)))
				.thenReturn(patient("7", "1", null));

		record(requestOnBase("Patient", TENANT), patientEvent("read", BASE + "/Patient/7"));

		AuditEventEntityComponent entity = patientEntity(capturedEvent());
		assertFalse(entity.getWhat().hasIdentifier());
		assertEquals(BASE + "/Patient/7", entity.getWhat().getReference());
	}

	@Test
	void looksUpNoPatientOnAnotherServer() {
		record(requestOnBase("Patient", TENANT), patientEvent("read", "https://other.example/baseR4/TENANT-A/Patient/7"));

		verify(myPatientDao, never()).read(any(IdType.class), any(RequestDetails.class), eq(true));
		assertFalse(patientEntity(capturedEvent()).getWhat().hasIdentifier());
	}

	@Test
	void takesTheEhrIdOfADeletedPatientFromItsLastVersion() {
		Patient deleted = patient("7", "3", null);
		ResourceMetadataKeyEnum.DELETED_AT.put(deleted, InstantType.now());
		when(myPatientDao.read(argThat(id -> id != null && !id.hasVersionIdPart()), any(RequestDetails.class), eq(true)))
				.thenReturn(deleted);
		when(myPatientDao.read(argThat(id -> id != null && "2".equals(id.getVersionIdPart())), any(RequestDetails.class), eq(true)))
				.thenReturn(patient("7", "2", "ehr-9"));

		record(requestOnBase("Patient", TENANT), patientEvent("delete", BASE + "/Patient/7"));

		assertEquals("ehr-9", patientEntity(capturedEvent()).getWhat().getIdentifier().getValue());
	}

	@Test
	void storesTheEventAndLogsNoContentWhenTheLookupFails() {
		when(myPatientDao.read(any(IdType.class), any(RequestDetails.class), eq(true)))
				.thenThrow(new InternalErrorException("HAPI-2001: Failed to load Patient/secret-123"));

		record(requestOnBase("Patient", TENANT), patientEvent("read", BASE + "/Patient/7"));

		assertFalse(patientEntity(capturedEvent()).getWhat().hasIdentifier());
		String message = onlyErrorLogged().getFormattedMessage();
		assertTrue(message.contains("EHR patient id") && message.contains("HAPI-2001"), message);
		assertFalse(message.contains("secret-123"), message);
	}

	@Test
	void keepsOnlyTheReferenceAndLogsNoErrorWhenThePatientIsNotStored() {
		when(myPatientDao.read(any(IdType.class), any(RequestDetails.class), eq(true)))
				.thenThrow(new ResourceNotFoundException("HAPI-2001: Resource Patient/7 is not known"));

		record(requestOnBase("Patient", TENANT), patientEvent("read", BASE + "/Patient/7"));

		AuditEventEntityComponent entity = patientEntity(capturedEvent());
		assertFalse(entity.getWhat().hasIdentifier());
		assertEquals(BASE + "/Patient/7", entity.getWhat().getReference());
		assertTrue(myAppender.list.stream().noneMatch(e -> e.getLevel() == Level.ERROR), myAppender.list.toString());
	}

	@Test
	void aPatientThatIsNotStoredCostsOnlyItsOwnEhrId() {
		when(myPatientDao.read(argThat(id -> id != null && "7".equals(id.getIdPart())), any(RequestDetails.class), eq(true)))
				.thenThrow(new ResourceNotFoundException("HAPI-2001: Resource Patient/7 is not known"));
		when(myPatientDao.read(argThat(id -> id != null && "8".equals(id.getIdPart())), any(RequestDetails.class), eq(true)))
				.thenReturn(patient("8", "1", "ehr-8"));
		AuditEvent event = patientEvent("search-type", BASE + "/Patient/7");
		AuditEventEntityComponent second = event.addEntity().setWhat(new Reference(BASE + "/Patient/8"));
		second.getRole().setSystem("http://terminology.hl7.org/CodeSystem/object-role").setCode("1");

		record(requestOnBase("Patient", TENANT), event);

		List<AuditEventEntityComponent> patients = capturedEvent().getEntity().stream()
				.filter(e -> "1".equals(e.getRole().getCode()))
				.toList();
		assertFalse(patients.get(0).getWhat().hasIdentifier());
		assertEquals("ehr-8", patients.get(1).getWhat().getIdentifier().getValue());
	}

	@Test
	void keepsOnlyTheReferenceWhenADeletedPatientsPriorVersionWasExpunged() {
		Patient deleted = patient("7", "3", null);
		ResourceMetadataKeyEnum.DELETED_AT.put(deleted, InstantType.now());
		when(myPatientDao.read(argThat(id -> id != null && !id.hasVersionIdPart()), any(RequestDetails.class), eq(true)))
				.thenReturn(deleted);
		when(myPatientDao.read(argThat(id -> id != null && "2".equals(id.getVersionIdPart())), any(RequestDetails.class), eq(true)))
				.thenThrow(new ResourceNotFoundException("HAPI-0979: Version 2 is not known"));

		record(requestOnBase("Patient", TENANT), patientEvent("delete", BASE + "/Patient/7"));

		assertFalse(patientEntity(capturedEvent()).getWhat().hasIdentifier());
		assertTrue(myAppender.list.stream().noneMatch(e -> e.getLevel() == Level.ERROR), myAppender.list.toString());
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

	/** Mimics BalpCaptureInterceptor: the request is held while the server handles it. */
	private void record(RequestDetails theRequest, AuditEvent theEvent) {
		BalpRequestContext.enter(theRequest);
		mySink.recordAuditEvent(theEvent);
	}

	private static RequestDetails request(String theResourceName, String theTenant) {
		ServletRequestDetails request = new ServletRequestDetails();
		request.setResourceName(theResourceName);
		request.setTenantId(theTenant);
		return request;
	}

	/** A request whose server base is known, as it is for a real servlet request. */
	private static RequestDetails requestOnBase(String theResourceName, String theTenant) {
		ServletRequestDetails request = new ServletRequestDetails() {
			@Override
			public String getFhirServerBase() {
				return BASE;
			}
		};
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

	/** An event with the client, server and user agents HAPI always adds. */
	private static AuditEvent event(String theSubtype, String theWhat) {
		AuditEvent event = new AuditEvent();
		event.addSubtype().setSystem("http://hl7.org/fhir/restful-interaction").setCode(theSubtype);
		event.addAgent();
		event.addAgent();
		event.addAgent().setRequestor(true);
		if (theWhat != null) {
			event.addEntity().setWhat(new Reference(theWhat));
		}
		return event;
	}

	private static AuditEvent patientEvent(String theSubtype, String thePatientReference) {
		AuditEvent event = event(theSubtype, null);
		AuditEventEntityComponent entity = event.addEntity().setWhat(new Reference(thePatientReference));
		entity.getRole().setSystem("http://terminology.hl7.org/CodeSystem/object-role").setCode("1");
		return event;
	}

	private static AuditEventEntityComponent patientEntity(AuditEvent theEvent) {
		return theEvent.getEntity().stream()
				.filter(e -> "1".equals(e.getRole().getCode()))
				.findFirst()
				.orElseThrow();
	}

	private static Patient patient(String theId, String theVersion, String theEhrId) {
		Patient patient = new Patient();
		patient.setId(new IdType("Patient", theId, theVersion));
		patient.addIdentifier().setSystem("urn:other").setValue("not-this-one");
		if (theEhrId != null) {
			patient.addIdentifier()
					.setType(new CodeableConcept(new Coding("http://elimu.io/identifier", "fhir-resource-id", null)))
					.setSystem(EHR_SYSTEM)
					.setValue(theEhrId);
		}
		return patient;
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
