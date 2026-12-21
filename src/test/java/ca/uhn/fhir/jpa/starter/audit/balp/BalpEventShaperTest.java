package ca.uhn.fhir.jpa.starter.audit.balp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.hl7.fhir.r4.model.AuditEvent;
import org.hl7.fhir.r4.model.AuditEvent.AuditEventAgentComponent;
import org.hl7.fhir.r4.model.AuditEvent.AuditEventAgentNetworkComponent;
import org.hl7.fhir.r4.model.CodeType;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.Extension;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Reference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;

import ca.uhn.fhir.jpa.starter.identity.ActingIdentity;
import ca.uhn.fhir.jpa.starter.identity.ActingIdentityResolver;
import ca.uhn.fhir.jpa.starter.identity.CallingClient;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.storage.interceptor.balp.BalpProfileEnum;

/**
 * The required agent slices of every BALP profile HAPI emits, for each acting-identity state, after
 * shaping.
 */
class BalpEventShaperTest {

	private static final String BASE = "https://fhir-r4-baystate.elimuinformatics.com/baseR4/TENANT-A";
	private static final String SERVER_IDENTITY = "hapi-fhir-r4-baystate";
	private static final String AZP = "analytics-workers";
	private static final String EHR_BASE = "https://ehr.example/fhir/R4";
	private static final String SERVICES = "https://elimu.io/systems/services";
	private static final String DCM = "http://dicom.nema.org/resources/ontology/DCM";

	private final BalpEventShaper myShaper = new BalpEventShaper(SERVER_IDENTITY);
	private final BalpAuditContextServices myContextServices = new BalpAuditContextServices();

	static Stream<Arguments> everyProfileAndIdentity() {
		return Arrays.stream(BalpProfileEnum.values())
				.flatMap(profile -> Arrays.stream(ActingIdentity.State.values()).map(state -> Arguments.of(profile, state)));
	}

	@ParameterizedTest(name = "{0} {1}")
	@MethodSource("everyProfileAndIdentity")
	void shapesTheRequiredSlices(BalpProfileEnum theProfile, ActingIdentity.State theState) {
		RequestDetails request = request(identity(theState), AZP);
		AuditEvent event = hapiEvent(theProfile, request);

		assertTrue(myShaper.shape(event, request));

		AuditEventAgentComponent client = event.getAgent().get(0);
		AuditEventAgentComponent server = event.getAgent().get(1);
		boolean read = theProfile == BalpProfileEnum.BASIC_READ || theProfile == BalpProfileEnum.PATIENT_READ;
		assertRole(read ? new Coding(DCM, "110152", null) : theProfile.getAgentClientTypeCoding(), client);
		assertRole(read ? new Coding(DCM, "110153", null) : theProfile.getAgentServerTypeCoding(), server);

		assertServiceIdentifier(AZP, client.getWho().getIdentifier());
		assertEquals(AZP, client.getWho().getDisplay());
		assertFalse(client.getRequestor());
		assertNetworkUnknown(client);
		assertServiceIdentifier(SERVER_IDENTITY, server.getWho().getIdentifier());
		assertFalse(server.getRequestor());
		assertServiceIdentifier(SERVER_IDENTITY, event.getSource().getObserver().getIdentifier());

		assertUserAgent(theState, event);
	}

	@Test
	void theCreateUpdateQueryAndDeleteRolesAreLeftAsHapiHasThem() {
		// The IHE profiles for these already match HAPI; only Read is inverted.
		assertEquals("110153", BalpProfileEnum.BASIC_CREATE.getAgentClientTypeCoding().getCode());
		assertEquals("110152", BalpProfileEnum.BASIC_CREATE.getAgentServerTypeCoding().getCode());
		assertEquals("110153", BalpProfileEnum.BASIC_READ.getAgentClientTypeCoding().getCode(),
				"HAPI still inverts Read; if this fails, HAPI fixed it and the swap must go");
	}

	@Test
	void aClientWithNoAzpStaysUnknownWithNoDisplay() {
		RequestDetails request = request(ActingIdentity.NO_PERSON, null);
		AuditEvent event = hapiEvent(BalpProfileEnum.BASIC_QUERY, request);

		myShaper.shape(event, request);

		Identifier identifier = event.getAgent().get(0).getWho().getIdentifier();
		assertEquals("unknown", identifier.getValue());
		assertNull(event.getAgent().get(0).getWho().getDisplay());
		assertNetworkUnknown(event.getAgent().get(0));
	}

	@Test
	void leavesAnEventWithUnexpectedAgentsUnchanged() {
		RequestDetails request = request(ActingIdentity.NO_PERSON, AZP);
		AuditEvent event = hapiEvent(BalpProfileEnum.BASIC_READ, request);
		event.getAgent().remove(2);

		assertFalse(myShaper.shape(event, request));

		assertEquals(2, event.getAgent().size());
		assertRole(new Coding(DCM, "110153", null), event.getAgent().get(0));
	}

	private static void assertUserAgent(ActingIdentity.State theState, AuditEvent theEvent) {
		List<AuditEventAgentComponent> requestors =
				theEvent.getAgent().stream().filter(AuditEventAgentComponent::getRequestor).toList();
		if (theState == ActingIdentity.State.NO_PERSON) {
			assertEquals(2, theEvent.getAgent().size(), "no user agent");
			assertTrue(requestors.isEmpty());
			return;
		}
		assertEquals(3, theEvent.getAgent().size());
		assertEquals(1, requestors.size());
		Reference who = theEvent.getAgent().get(2).getWho();
		assertTrue(theEvent.getAgent().get(2).getRequestor());
		switch (theState) {
			case PRACTITIONER -> {
				assertEquals(EHR_BASE, who.getIdentifier().getSystem());
				assertEquals("prac-1", who.getIdentifier().getValue());
				assertFalse(who.hasReference());
			}
			case PATIENT -> {
				assertEquals(BASE + "/Patient/456", who.getReference());
				assertFalse(who.hasIdentifier());
			}
			case LOST -> {
				assertFalse(who.hasIdentifier() || who.hasReference() || who.hasDisplay(), "only the extension");
				assertEquals(1, who.getExtension().size());
				Extension reason = who.getExtension().get(0);
				assertEquals("http://hl7.org/fhir/StructureDefinition/data-absent-reason", reason.getUrl());
				assertEquals("unknown", ((CodeType) reason.getValue()).getValue());
			}
			default -> throw new AssertionError(theState);
		}
	}

	/** HAPI's IP-address type is gone, and only the data-absent-reason is left. */
	private static void assertNetworkUnknown(AuditEventAgentComponent theClient) {
		AuditEventAgentNetworkComponent network = theClient.getNetwork();
		assertFalse(network.hasType() || network.hasAddress(), "no type or address");
		assertEquals(1, network.getExtension().size());
		Extension reason = network.getExtension().get(0);
		assertEquals("http://hl7.org/fhir/StructureDefinition/data-absent-reason", reason.getUrl());
		assertEquals("unknown", ((CodeType) reason.getValue()).getValue());
	}

	private static void assertServiceIdentifier(String theValue, Identifier theIdentifier) {
		assertEquals(SERVICES, theIdentifier.getSystem());
		assertEquals(theValue, theIdentifier.getValue());
	}

	private static void assertRole(Coding theExpected, AuditEventAgentComponent theAgent) {
		List<Coding> codings = theAgent.getType().getCoding();
		assertEquals(1, codings.size(), "one role coding");
		assertEquals(theExpected.getSystem(), codings.get(0).getSystem());
		assertEquals(theExpected.getCode(), codings.get(0).getCode());
	}

	private static ActingIdentity identity(ActingIdentity.State theState) {
		return switch (theState) {
			case PRACTITIONER -> ActingIdentityResolver.resolve(
					JWT.decode(JWT.create().withClaim("practitioner", EHR_BASE + "/Practitioner/prac-1").sign(Algorithm.none())),
					null,
					List.of());
			case PATIENT -> ActingIdentityResolver.resolve(
					JWT.decode(JWT.create().withClaim("patient", "456").sign(Algorithm.none())), null, List.of());
			case NO_PERSON -> ActingIdentity.NO_PERSON;
			case LOST -> ActingIdentity.LOST;
		};
	}

	private static RequestDetails request(ActingIdentity theIdentity, String theAzp) {
		RequestDetails request = mock(RequestDetails.class);
		Map<Object, Object> userData = new HashMap<>();
		userData.put(ActingIdentity.USER_DATA_KEY, theIdentity);
		when(request.getUserData()).thenReturn(userData);
		when(request.getFhirServerBase()).thenReturn(BASE);
		CallingClient.store(request, theAzp);
		return request;
	}

	/** The agents and observer as HAPI 8.0.0's createAuditEventCommon builds them. */
	private AuditEvent hapiEvent(BalpProfileEnum theProfile, RequestDetails theRequest) {
		AuditEvent event = new AuditEvent();
		event.getMeta().addProfile(theProfile.getProfileUrl());
		event.getSource().getObserver().setDisplay(BASE);

		AuditEventAgentComponent client = event.addAgent();
		client.setWho(myContextServices.getAgentClientWho(theRequest));
		client.getType().addCoding(theProfile.getAgentClientTypeCoding());
		client.getWho().setDisplay(myContextServices.getNetworkAddress(theRequest));
		client.getNetwork().setAddress(myContextServices.getNetworkAddress(theRequest));
		client.getNetwork().setType(myContextServices.getNetworkAddressType(theRequest));
		client.setRequestor(false);

		AuditEventAgentComponent server = event.addAgent();
		server.getType().addCoding(theProfile.getAgentServerTypeCoding());
		server.getWho().setDisplay(BASE);
		server.getNetwork().setAddress(BASE);
		server.setRequestor(false);

		AuditEventAgentComponent user = event.addAgent();
		user.getType().addCoding().setSystem("http://terminology.hl7.org/CodeSystem/v3-ParticipationType").setCode("IRCP");
		user.setWho(myContextServices.getAgentUserWho(theRequest));
		user.setRequestor(true);

		BalpRequestContext.take();
		return event;
	}
}
