package ca.uhn.fhir.jpa.starter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.hl7.fhir.instance.model.api.IIdType;
import org.hl7.fhir.r4.model.AuditEvent;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.CodeType;
import org.hl7.fhir.r4.model.CodeableConcept;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.Enumerations;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.IntegerType;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Parameters;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.SearchParameter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.sun.net.httpserver.HttpServer;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.api.dao.IFhirResourceDao;
import ca.uhn.fhir.rest.api.CacheControlDirective;
import ca.uhn.fhir.rest.api.DeleteCascadeModeEnum;
import ca.uhn.fhir.rest.api.MethodOutcome;
import ca.uhn.fhir.interceptor.model.RequestPartitionId;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import ca.uhn.fhir.rest.client.api.IGenericClient;
import ca.uhn.fhir.rest.client.api.ServerValidationModeEnum;
import ca.uhn.fhir.rest.client.interceptor.UrlTenantSelectionInterceptor;
import ca.uhn.fhir.rest.gclient.TokenClientParam;
import ca.uhn.fhir.rest.server.exceptions.BaseServerResponseException;
import ca.uhn.fhir.rest.server.exceptions.ResourceVersionConflictException;
import ca.uhn.fhir.rest.server.provider.ProviderConstants;
import ca.uhn.fhir.rest.server.util.ISearchParamRegistry;

/**
 * BALP capture on a partitioned server: each RESTful data access leaves one AuditEvent in the
 * partition it touched.
 */
@ExtendWith(SpringExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = {Application.class}, properties = {
  "spring.datasource.url=jdbc:h2:mem:dbr4-balp",
  "hapi.fhir.fhir_version=r4",
  "hapi.fhir.cr_enabled=false",
  "hapi.fhir.partitioning.partitioning_include_in_search_hashes=false",
  "hapi.fhir.partitioning.request_tenant_partitioning_mode=true",
  "hapi.fhir.oauth.enabled=true",
  "hapi.fhir.oauth.issuer=http://test-issuer",
  "hapi.fhir.oauth.client_id=client-a",
  "hapi.fhir.oauth.user_role=user-role",
  "hapi.fhir.oauth.admin_role=admin-role",
  "hapi.fhir.oauth.audit_role=audit-api-role",
  "hapi.fhir.audit.enabled=true",
  "hapi.fhir.audit.server_identity=hapi-fhir-r4-test",
  "hapi.fhir.custom-interceptor-classes=ca.uhn.fhir.jpa.starter.interceptor.CorrelationIdInterceptor,ca.uhn.fhir.jpa.starter.audit.balp.BalpCaptureInterceptor",
  "hapi.fhir.oauth.identity_header_clients=analytics-workers",
  "hapi.fhir.allow_cascading_deletes=true",
  "hapi.fhir.allow_external_references=true",
  // Upstream sets HAPI's batch pool size from both settings, and the second wins. Two workers make
  // the batch test reuse a worker that an earlier batch ran on.
  "hapi.fhir.bundle_batch_pool_size=2",
  "hapi.fhir.bundle_batch_pool_max_size=2"
})
class BalpAuditR4IT {

  private static final String KEY_ID = "test-kid";
  private static final String CLIENT_ID = "client-a";
  private static final String TENANT_A = "TENANT-A";
  private static final String TENANT_B = "TENANT-B";
  private static final String SERVICES = "https://elimu.io/systems/services";
  private static final String EHR_BASE = "https://ehr.example/fhir/R4";

  private static HttpServer ourJwksServer;
  private static RSAPublicKey ourPublicKey;
  private static RSAPrivateKey ourPrivateKey;
  private static String ourJwksUrl;
  private static boolean ourSearchParametersLoaded;

  @SpyBean
  private DaoRegistry myDaoRegistry;

  @Autowired
  private ISearchParamRegistry mySearchParamRegistry;

  @LocalServerPort
  private int port;

  private UrlTenantSelectionInterceptor myTenantInterceptor;
  private IGenericClient myClient;
  private String myAdminToken;
  private String myAuditToken;
  private String myPatientId;

  @DynamicPropertySource
  static void registerDynamicProperties(DynamicPropertyRegistry registry) {
    ensureJwksServer();
    registry.add("hapi.fhir.oauth.jwks_url", () -> ourJwksUrl);
  }

  @AfterAll
  static void tearDownJwksServer() {
    if (ourJwksServer != null) {
      ourJwksServer.stop(0);
    }
  }

  @BeforeEach
  void beforeEach() {
    myTenantInterceptor = new UrlTenantSelectionInterceptor();
    FhirContext ctx = FhirContext.forR4();
    ctx.getRestfulClientFactory().setServerValidationMode(ServerValidationModeEnum.NEVER);
    ctx.getRestfulClientFactory().setSocketTimeout(1200 * 1000);
    myClient = ctx.newRestfulGenericClient("http://localhost:" + port + "/fhir/");
    myClient.registerInterceptor(myTenantInterceptor);

    myAdminToken = tokenForRoles(List.of("admin-role"));
    myAuditToken = tokenForRoles(List.of("audit-api-role"));
    ensureTenantExists(1, TENANT_A);
    ensureTenantExists(2, TENANT_B);
    loadAuditEventSearchParameters();

    myTenantInterceptor.setTenantId(TENANT_A);
    myPatientId = myClient.create().resource(new Patient().setActive(true))
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute().getId().getIdPart();
  }

  @Test
  void create_recordsOneEventInTheRequestPartition() {
    assertOneEventInTenantA("create", () -> createObservation());
  }

  @Test
  void read_recordsOneEventInTheRequestPartition() {
    IIdType id = createObservation();
    assertOneEventInTenantA("read", () -> myClient.read().resource(Observation.class).withId(id.toUnqualifiedVersionless())
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .cacheControl(new CacheControlDirective().setNoCache(true))
      .execute());
  }

  @Test
  void search_recordsOneEventInTheRequestPartition() {
    createObservation();
    assertOneEventInTenantA("search-type", () -> myClient.search().forResource(Observation.class)
      .where(Observation.SUBJECT.hasId("Patient/" + myPatientId))
      .returnBundle(Bundle.class)
      .cacheControl(new CacheControlDirective().setNoCache(true))
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute());
  }

  @Test
  void update_recordsOneEventInTheRequestPartition() {
    IIdType id = createObservation();
    Observation changed = observation();
    changed.setId(id.toUnqualifiedVersionless());
    changed.setStatus(Observation.ObservationStatus.AMENDED);
    assertOneEventInTenantA("update", () -> myClient.update().resource(changed)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute());
  }

  @Test
  void delete_recordsOneEventInTheRequestPartition() {
    IIdType id = createObservation().toUnqualifiedVersionless();
    assertOneEventInTenantA("delete", () -> myClient.delete().resourceById(id)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute());

    String reference = serverBase(TENANT_A) + "/" + id.getValue();
    List<String> references = storedEntityReferences(latestAuditEventInTenantA());
    assertTrue(references.contains(reference),
      "the event references the resource by the request's absolute base: " + references);
    List<AuditEvent> events = auditEventsByEntity(reference);
    assertTrue(events.stream().anyMatch(e -> "delete".equals(e.getSubtypeFirstRep().getCode())),
      "the delete event is found by entity with the absolute reference");
  }

  /** A GET entry is handled as a sub-request, which takes the client's tenant. */
  @Test
  void aTransactionWithAWriteAndAReadEntry_recordsBothEventsInTheRequestPartition() {
    IIdType existing = createObservation().toUnqualifiedVersionless();
    Bundle transaction = new Bundle().setType(Bundle.BundleType.TRANSACTION);
    transaction.addEntry().setResource(observation())
      .getRequest().setMethod(Bundle.HTTPVerb.POST).setUrl("Observation");
    transaction.addEntry()
      .getRequest().setMethod(Bundle.HTTPVerb.GET).setUrl(existing.getValue());

    int beforeA = auditEventCount(TENANT_A);
    int beforeB = auditEventCount(TENANT_B);
    myTenantInterceptor.setTenantId(TENANT_A);
    myClient.transaction().withBundle(transaction)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute();

    assertEquals(beforeA + 2, auditEventCount(TENANT_A), "a create and a read event in " + TENANT_A);
    assertEquals(beforeB, auditEventCount(TENANT_B), "no event in " + TENANT_B);
  }

  /** The entry's own target type, not the transaction's, tells the sink the search is of AuditEvents. */
  @Test
  void aTransactionEntrySearchingAuditEvents_recordsNothing() {
    Bundle transaction = new Bundle().setType(Bundle.BundleType.TRANSACTION);
    transaction.addEntry()
      .getRequest().setMethod(Bundle.HTTPVerb.GET).setUrl("AuditEvent?_count=1");

    int before = auditEventCount(TENANT_A);
    myTenantInterceptor.setTenantId(TENANT_A);
    myClient.transaction().withBundle(transaction)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute();

    assertEquals(before, auditEventCount(TENANT_A));
  }

  /**
   * HAPI runs a batch's GET entries on a worker pool. Tenant A's batch leaves both workers having run
   * one of its entries, so tenant B's entries run on a worker that last handled tenant A.
   */
  @Test
  void aBatchReadOnAReusedWorker_recordsTheEventInItsOwnPartition() {
    IIdType patientA = createPatient();
    myTenantInterceptor.setTenantId(TENANT_B);
    IIdType patientB = myClient.create().resource(new Patient().setActive(true))
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute().getId().toUnqualifiedVersionless();

    myTenantInterceptor.setTenantId(TENANT_A);
    myClient.transaction().withBundle(batchOfReads(patientA, 2))
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute();

    int beforeA = auditEventCount(TENANT_A);
    int beforeB = auditEventCount(TENANT_B);
    myTenantInterceptor.setTenantId(TENANT_B);
    myClient.transaction().withBundle(batchOfReads(patientB, 2))
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute();

    assertEquals(beforeB + 2, auditEventCount(TENANT_B), "both read events in " + TENANT_B);
    assertEquals(beforeA, auditEventCount(TENANT_A), "no event in " + TENANT_A);
  }

  private static Bundle batchOfReads(IIdType theResource, int theCount) {
    Bundle batch = new Bundle().setType(Bundle.BundleType.BATCH);
    for (int i = 0; i < theCount; i++) {
      batch.addEntry().getRequest().setMethod(Bundle.HTTPVerb.GET).setUrl(theResource.getValue());
    }
    return batch;
  }

  @Test
  void aPatientRead_isFoundByTheVersionlessAbsoluteReference() {
    IIdType patient = createPatient();
    readPatient(patient);
    String reference = serverBase(TENANT_A) + "/" + patient.getValue();

    assertTrue(auditEventsByEntity(reference).stream().anyMatch(e -> "read".equals(e.getSubtypeFirstRep().getCode())),
      "found by entity");
    assertTrue(auditEventsByEntityPatient(reference).stream().anyMatch(e -> "read".equals(e.getSubtypeFirstRep().getCode())),
      "found by entity-patient");
  }

  @Test
  void deletingAPatientReferencedOnlyByAuditEvents_succeedsAndKeepsTheEvents() {
    IIdType patient = createPatient();
    readPatient(patient);
    int before = auditEventCount(TENANT_A);

    myTenantInterceptor.setTenantId(TENANT_A);
    myClient.delete().resourceById(patient)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute();

    assertEquals(before + 1, auditEventCount(TENANT_A), "the delete adds an event and removes none");
  }

  @Test
  void aCascadingDelete_keepsEveryAuditEvent() {
    IIdType patient = createPatient();
    readPatient(patient);
    myTenantInterceptor.setTenantId(TENANT_A);
    Observation observation = observation();
    observation.setSubject(new Reference(patient));
    myClient.create().resource(observation)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute();
    Set<String> before = auditEventIds(TENANT_A);

    myTenantInterceptor.setTenantId(TENANT_A);
    myClient.delete().resourceById(patient)
      .cascade(DeleteCascadeModeEnum.DELETE)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute();

    Set<String> after = auditEventIds(TENANT_A);
    assertTrue(after.containsAll(before), "the cascade removed no audit event");
    assertTrue(after.size() > before.size(), "the cascade was audited");
  }

  @Test
  void deletingAPatientStillReferencedByAnotherResource_isRefused() {
    // The patient is audited before the Observation references it, so the refusal has to come from
    // the Observation and not from an AuditEvent.
    IIdType patient = createPatient();
    readPatient(patient);
    myTenantInterceptor.setTenantId(TENANT_A);
    Observation observation = observation();
    observation.setSubject(new Reference(patient));
    myClient.create().resource(observation)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute();

    myTenantInterceptor.setTenantId(TENANT_A);
    ResourceVersionConflictException refused = assertThrows(ResourceVersionConflictException.class,
      () -> myClient.delete().resourceById(patient)
        .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
        .execute());
    assertTrue(refused.getMessage().contains("Observation/"), refused.getMessage());
    assertFalse(refused.getMessage().contains("AuditEvent/"), refused.getMessage());
  }

  @Test
  void readingAndSearchingAuditEvents_recordsNothing() {
    String existing = latestAuditEventIdInTenantA();
    int before = auditEventCount(TENANT_A);

    myTenantInterceptor.setTenantId(TENANT_A);
    myClient.read().resource(AuditEvent.class).withId(existing)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAuditToken))
      .cacheControl(new CacheControlDirective().setNoCache(true))
      .execute();
    myClient.search().forResource(AuditEvent.class).returnBundle(Bundle.class)
      .cacheControl(new CacheControlDirective().setNoCache(true))
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAuditToken))
      .execute();

    assertEquals(before, auditEventCount(TENANT_A));
  }

  @Test
  void followingTheNextLinkOfAnAuditEventSearch_recordsNothing() {
    createObservation();
    createObservation();
    int before = auditEventCount(TENANT_A);

    // The admin token, because the audit role cannot follow a _getpages link: that request has no
    // resource name, so the authorization interceptor does not see it as an AuditEvent request.
    myTenantInterceptor.setTenantId(TENANT_A);
    Bundle firstPage = myClient.search().forResource(AuditEvent.class)
      .count(1)
      .returnBundle(Bundle.class)
      .cacheControl(new CacheControlDirective().setNoCache(true))
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute();
    assertNotNull(firstPage.getLink(Bundle.LINK_NEXT), "the search needs a second page");
    Bundle secondPage = myClient.loadPage().next(firstPage)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute();
    assertEquals(1, secondPage.getEntry().size());
    assertEquals("AuditEvent", secondPage.getEntryFirstRep().getResource().fhirType());

    assertEquals(before, auditEventCount(TENANT_A));
  }

  @Test
  @SuppressWarnings("unchecked")
  void aFailedAuditWrite_doesNotFailTheRequest() {
    IFhirResourceDao<AuditEvent> failingDao = mock(IFhirResourceDao.class);
    when(failingDao.create(any(AuditEvent.class), any(RequestDetails.class)))
      .thenThrow(new IllegalStateException("audit store unavailable"));
    doReturn(failingDao).when(myDaoRegistry).getResourceDao(AuditEvent.class);
    int before;
    IIdType id;
    try {
      before = auditEventCount(TENANT_A);
      myTenantInterceptor.setTenantId(TENANT_A);
      MethodOutcome outcome = myClient.create().resource(observation())
        .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
        .execute();
      assertTrue(outcome.getCreated());
      id = outcome.getId().toUnqualifiedVersionless();
    } finally {
      org.mockito.Mockito.reset(myDaoRegistry);
    }

    assertEquals(before, auditEventCount(TENANT_A));
    myTenantInterceptor.setTenantId(TENANT_A);
    Observation stored = myClient.read().resource(Observation.class).withId(id)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute();
    assertEquals(id.getIdPart(), stored.getIdElement().getIdPart());
  }

  @Test
  void aPractitionerRead_namesTheClientTheServerAndThePractitioner() {
    IIdType id = createObservation().toUnqualifiedVersionless();
    String token = token(List.of("admin-role"),
      Map.of("azp", "hypertension-api", "practitioner", EHR_BASE + "/Practitioner/prac-1"));

    myTenantInterceptor.setTenantId(TENANT_A);
    myClient.read().resource(Observation.class).withId(id)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(token))
      .cacheControl(new CacheControlDirective().setNoCache(true))
      .execute();

    AuditEvent event = latestAuditEventInTenantA();
    assertEquals("read", event.getSubtypeFirstRep().getCode());
    assertEquals(3, event.getAgent().size());
    AuditEvent.AuditEventAgentComponent client = event.getAgent().get(0);
    assertEquals("110152", client.getType().getCodingFirstRep().getCode(), "Read client is Destination Role ID");
    assertEquals(SERVICES, client.getWho().getIdentifier().getSystem());
    assertEquals("hypertension-api", client.getWho().getIdentifier().getValue());
    assertEquals("hypertension-api", client.getWho().getDisplay());
    assertFalse(client.getNetwork().hasType() || client.getNetwork().hasAddress(), "no IP-address claim");
    assertEquals("unknown",
      ((CodeType) client.getNetwork().getExtensionByUrl("http://hl7.org/fhir/StructureDefinition/data-absent-reason").getValue()).getValue());
    AuditEvent.AuditEventAgentComponent server = event.getAgent().get(1);
    assertEquals("110153", server.getType().getCodingFirstRep().getCode(), "Read server is Source Role ID");
    assertEquals("hapi-fhir-r4-test", server.getWho().getIdentifier().getValue());
    assertEquals("hapi-fhir-r4-test", event.getSource().getObserver().getIdentifier().getValue());
    AuditEvent.AuditEventAgentComponent user = event.getAgent().get(2);
    assertTrue(user.getRequestor());
    assertEquals(EHR_BASE, user.getWho().getIdentifier().getSystem());
    assertEquals("prac-1", user.getWho().getIdentifier().getValue());
  }

  @Test
  void aReadNoPersonCaused_hasNoUserAgent() {
    IIdType id = createObservation().toUnqualifiedVersionless();
    String token = token(List.of("admin-role"), Map.of("azp", "analytics-workers"));

    myTenantInterceptor.setTenantId(TENANT_A);
    myClient.read().resource(Observation.class).withId(id)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(token))
      .withAdditionalHeader("X-Request-User", "none")
      .cacheControl(new CacheControlDirective().setNoCache(true))
      .execute();

    AuditEvent event = latestAuditEventInTenantA();
    assertEquals(2, event.getAgent().size(), "client and server only");
    assertFalse(event.getAgent().stream().anyMatch(AuditEvent.AuditEventAgentComponent::getRequestor));
    assertEquals("analytics-workers", event.getAgent().get(0).getWho().getIdentifier().getValue());
  }

  @Test
  void aPatientRead_carriesTheEhrIdAndIsFoundByIt() {
    IIdType patient = createPatientWithEhrId("ehr-read-1");
    readPatient(patient);

    AuditEvent event = latestAuditEventInTenantA();
    assertEquals("read", event.getSubtypeFirstRep().getCode());
    Identifier ehrId = patientEntity(event).getWhat().getIdentifier();
    assertEquals(EHR_BASE, ehrId.getSystem());
    assertEquals("ehr-read-1", ehrId.getValue());
    assertTrue(auditEventsByEntityPatientIdentifier(EHR_BASE, "ehr-read-1").stream()
        .anyMatch(e -> "read".equals(e.getSubtypeFirstRep().getCode())),
      "found by entity-patient with the EHR id");
  }

  @Test
  void deletingAPatient_recordsTheEhrIdFromItsLastVersion() {
    IIdType patient = createPatientWithEhrId("ehr-delete-1");

    myTenantInterceptor.setTenantId(TENANT_A);
    myClient.delete().resourceById(patient)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute();

    AuditEvent event = latestAuditEventInTenantA();
    assertEquals("delete", event.getSubtypeFirstRep().getCode());
    assertEquals("ehr-delete-1", patientEntity(event).getWhat().getIdentifier().getValue());
  }

  /** Runs the access in TENANT-A and checks it left exactly one event there, and none in TENANT-B. */
  private void assertOneEventInTenantA(String theSubtype, Supplier<?> theAccess) {
    int beforeA = auditEventCount(TENANT_A);
    int beforeB = auditEventCount(TENANT_B);

    myTenantInterceptor.setTenantId(TENANT_A);
    theAccess.get();

    assertEquals(beforeA + 1, auditEventCount(TENANT_A), "events in " + TENANT_A + " after " + theSubtype);
    assertEquals(beforeB, auditEventCount(TENANT_B), "events in " + TENANT_B + " after " + theSubtype);

    AuditEvent latest = latestAuditEventInTenantA();
    assertEquals(theSubtype, latest.getSubtypeFirstRep().getCode());
    assertFalse(latest.getEntity().stream().anyMatch(e -> e.hasDescription() || e.hasQuery()),
      "query text must not be stored");
  }

  private IIdType createObservation() {
    myTenantInterceptor.setTenantId(TENANT_A);
    return myClient.create().resource(observation())
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute().getId();
  }

  private IIdType createPatient() {
    myTenantInterceptor.setTenantId(TENANT_A);
    return myClient.create().resource(new Patient().setActive(true))
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute().getId().toUnqualifiedVersionless();
  }

  private IIdType createPatientWithEhrId(String theEhrId) {
    Patient patient = new Patient().setActive(true);
    patient.addIdentifier()
      .setType(new CodeableConcept(new Coding("http://elimu.io/identifier", "fhir-resource-id", null)))
      .setSystem(EHR_BASE)
      .setValue(theEhrId);
    myTenantInterceptor.setTenantId(TENANT_A);
    return myClient.create().resource(patient)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute().getId().toUnqualifiedVersionless();
  }

  private static AuditEvent.AuditEventEntityComponent patientEntity(AuditEvent theEvent) {
    return theEvent.getEntity().stream()
      .filter(e -> "1".equals(e.getRole().getCode()))
      .findFirst()
      .orElseThrow(() -> new AssertionError("no Patient entity"));
  }

  private List<AuditEvent> auditEventsByEntityPatientIdentifier(String theSystem, String theValue) {
    myTenantInterceptor.setTenantId(TENANT_A);
    Bundle result = myClient.search().forResource(AuditEvent.class)
      .where(new TokenClientParam("entity-patient").exactly().systemAndCode(theSystem, theValue))
      .returnBundle(Bundle.class)
      .cacheControl(new CacheControlDirective().setNoCache(true))
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAuditToken))
      .execute();
    return result.getEntry().stream().map(e -> (AuditEvent) e.getResource()).collect(Collectors.toList());
  }

  private void readPatient(IIdType thePatient) {
    myTenantInterceptor.setTenantId(TENANT_A);
    myClient.read().resource(Patient.class).withId(thePatient)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .cacheControl(new CacheControlDirective().setNoCache(true))
      .execute();
  }

  private Observation observation() {
    Observation observation = new Observation();
    observation.setStatus(Observation.ObservationStatus.FINAL);
    observation.getCode().setText("blood pressure");
    observation.setSubject(new Reference("Patient/" + myPatientId));
    return observation;
  }

  // This server does not permit _summary=count, so count one page that holds every event.
  private int auditEventCount(String theTenant) {
    myTenantInterceptor.setTenantId(theTenant);
    Bundle result = myClient.search().forResource(AuditEvent.class)
      .elementsSubset("id")
      .count(200)
      .returnBundle(Bundle.class)
      .cacheControl(new CacheControlDirective().setNoCache(true))
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAuditToken))
      .execute();
    assertFalse(result.getLink(Bundle.LINK_NEXT) != null, "more events than one page holds");
    return result.getEntry().size();
  }

  private Set<String> auditEventIds(String theTenant) {
    myTenantInterceptor.setTenantId(theTenant);
    Bundle result = myClient.search().forResource(AuditEvent.class)
      .elementsSubset("id")
      .count(200)
      .returnBundle(Bundle.class)
      .cacheControl(new CacheControlDirective().setNoCache(true))
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAuditToken))
      .execute();
    assertFalse(result.getLink(Bundle.LINK_NEXT) != null, "more events than one page holds");
    return result.getEntry().stream()
      .map(e -> e.getResource().getIdElement().getIdPart())
      .collect(Collectors.toSet());
  }

  private List<AuditEvent> auditEventsByEntityPatient(String theReference) {
    myTenantInterceptor.setTenantId(TENANT_A);
    Bundle result = myClient.search().forResource(AuditEvent.class)
      .where(new TokenClientParam("entity-patient").exactly().code(theReference))
      .returnBundle(Bundle.class)
      .cacheControl(new CacheControlDirective().setNoCache(true))
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAuditToken))
      .execute();
    return result.getEntry().stream().map(e -> (AuditEvent) e.getResource()).collect(Collectors.toList());
  }

  /**
   * The references as stored. A REST read strips the server's own base from references, so read the
   * event through the DAO instead.
   */
  private List<String> storedEntityReferences(AuditEvent theEvent) {
    SystemRequestDetails request = new SystemRequestDetails();
    request.setRequestPartitionId(RequestPartitionId.fromPartitionName(TENANT_A));
    AuditEvent stored = myDaoRegistry.getResourceDao(AuditEvent.class)
      .read(theEvent.getIdElement().toUnqualifiedVersionless(), request);
    return stored.getEntity().stream().map(e -> e.getWhat().getReference()).collect(Collectors.toList());
  }

  private String serverBase(String theTenant) {
    return "http://localhost:" + port + "/fhir/" + theTenant;
  }

  private List<AuditEvent> auditEventsByEntity(String theReference) {
    myTenantInterceptor.setTenantId(TENANT_A);
    Bundle result = myClient.search().forResource(AuditEvent.class)
      .where(AuditEvent.ENTITY.hasId(theReference))
      .returnBundle(Bundle.class)
      .cacheControl(new CacheControlDirective().setNoCache(true))
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAuditToken))
      .execute();
    return result.getEntry().stream().map(e -> (AuditEvent) e.getResource()).collect(Collectors.toList());
  }

  /**
   * The SearchParameter fhir-data loads into DEFAULT, so the test runs against the set every server
   * has. Audit references are absolute, so HAPI stores them as URLs rather than links and needs no
   * override for deletes.
   */
  private void loadAuditEventSearchParameters() {
    if (ourSearchParametersLoaded) {
      return;
    }
    SearchParameter entityPatient = new SearchParameter();
    entityPatient.setId("SearchParameter/auditevent-entity-patient");
    entityPatient.setUrl("https://elimu.io/fhir/SearchParameter/auditevent-entity-patient");
    entityPatient.setName("AuditEventEntityPatient");
    entityPatient.setStatus(Enumerations.PublicationStatus.ACTIVE);
    entityPatient.setCode("entity-patient");
    entityPatient.addBase("AuditEvent");
    entityPatient.setType(Enumerations.SearchParamType.TOKEN);
    entityPatient.setExpression("AuditEvent.entity.what.identifier | AuditEvent.entity.what.reference");
    entityPatient.setXpathUsage(SearchParameter.XPathUsageType.NORMAL);
    entityPatient.setDescription("entity-patient on AuditEvent");
    myTenantInterceptor.setTenantId("DEFAULT");
    myClient.update().resource(entityPatient)
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
      .execute();
    mySearchParamRegistry.forceRefresh();
    ourSearchParametersLoaded = true;
  }

  private AuditEvent latestAuditEventInTenantA() {
    myTenantInterceptor.setTenantId(TENANT_A);
    Bundle result = myClient.search().forResource(AuditEvent.class)
      .sort().descending("_lastUpdated")
      .count(1)
      .returnBundle(Bundle.class)
      .cacheControl(new CacheControlDirective().setNoCache(true))
      .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAuditToken))
      .execute();
    return (AuditEvent) result.getEntryFirstRep().getResource();
  }

  private String latestAuditEventIdInTenantA() {
    return latestAuditEventInTenantA().getIdElement().getIdPart();
  }

  private void ensureTenantExists(int tenantId, String tenantName) {
    myTenantInterceptor.setTenantId("DEFAULT");
    try {
      myClient.operation().onServer()
        .named(ProviderConstants.PARTITION_MANAGEMENT_CREATE_PARTITION)
        .withParameter(Parameters.class, ProviderConstants.PARTITION_MANAGEMENT_PARTITION_ID, new IntegerType(tenantId))
        .andParameter(ProviderConstants.PARTITION_MANAGEMENT_PARTITION_NAME, new CodeType(tenantName))
        .withAdditionalHeader(HttpHeaders.AUTHORIZATION, bearer(myAdminToken))
        .execute();
    } catch (BaseServerResponseException e) {
      String message = e.getMessage();
      boolean alreadyExists = e.getStatusCode() == 409 || (e.getStatusCode() == 400 && message != null
        && (message.contains("HAPI-1309") || message.contains("already defined") || message.contains("already exists")));
      if (!alreadyExists) {
        throw e;
      }
    }
  }

  private static String tokenForRoles(List<String> roles) {
    return token(roles, Map.of());
  }

  private static String token(List<String> roles, Map<String, String> theClaims) {
    com.auth0.jwt.JWTCreator.Builder builder = JWT.create();
    theClaims.forEach(builder::withClaim);
    return builder
      .withKeyId(KEY_ID)
      .withIssuer("http://test-issuer")
      .withSubject("test-subject")
      .withIssuedAt(Date.from(Instant.now()))
      .withExpiresAt(Date.from(Instant.now().plusSeconds(3600)))
      .withClaim("resource_access", Map.of(CLIENT_ID, Map.of("roles", roles)))
      .sign(Algorithm.RSA256(ourPublicKey, ourPrivateKey));
  }

  private static String bearer(String token) {
    return "Bearer " + token;
  }

  private static synchronized void ensureJwksServer() {
    if (ourJwksServer != null) {
      return;
    }
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048);
      KeyPair keyPair = generator.generateKeyPair();
      ourPublicKey = (RSAPublicKey) keyPair.getPublic();
      ourPrivateKey = (RSAPrivateKey) keyPair.getPrivate();

      ourJwksServer = HttpServer.create(new InetSocketAddress(0), 0);
      ourJwksServer.createContext("/jwks", exchange -> {
        byte[] response = buildJwksJson().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, response.length);
        try (java.io.OutputStream os = exchange.getResponseBody()) {
          os.write(response);
        }
      });
      ourJwksServer.start();
      ourJwksUrl = "http://localhost:" + ourJwksServer.getAddress().getPort() + "/jwks";
    } catch (IOException | NoSuchAlgorithmException e) {
      throw new RuntimeException("Failed to start local JWKS server", e);
    }
  }

  private static String buildJwksJson() {
    String e = base64Url(ourPublicKey.getPublicExponent());
    String n = base64Url(ourPublicKey.getModulus());
    return "{\"keys\":[{\"kty\":\"RSA\",\"kid\":\"" + KEY_ID + "\",\"alg\":\"RS256\",\"use\":\"sig\",\"n\":\"" + n + "\",\"e\":\"" + e + "\"}]}";
  }

  private static String base64Url(BigInteger value) {
    byte[] bytes = value.toByteArray();
    if (bytes.length > 1 && bytes[0] == 0) {
      byte[] trimmed = new byte[bytes.length - 1];
      System.arraycopy(bytes, 1, trimmed, 0, trimmed.length);
      bytes = trimmed;
    }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }
}
