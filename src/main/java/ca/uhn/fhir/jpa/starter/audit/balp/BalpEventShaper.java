package ca.uhn.fhir.jpa.starter.audit.balp;

import java.util.List;
import java.util.Set;

import org.hl7.fhir.r4.model.AuditEvent;
import org.hl7.fhir.r4.model.AuditEvent.AuditEventAgentComponent;
import org.hl7.fhir.r4.model.AuditEvent.AuditEventAgentNetworkComponent;
import org.hl7.fhir.r4.model.CodeType;
import org.hl7.fhir.r4.model.CodeableConcept;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Reference;

import ca.uhn.fhir.jpa.starter.identity.ActingIdentity;
import ca.uhn.fhir.jpa.starter.identity.CallingClient;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.storage.interceptor.balp.BalpProfileEnum;

/**
 * Corrects a BALP event as HAPI 8.0.0 builds it, so that it matches its IHE profile and names the
 * calling service, the person it acted for and the server that answered.
 *
 * <ul>
 *   <li>Read and PatientRead get client {@code 110152} and server {@code 110153}. HAPI has them the
 *       other way round, and the other profiles already match.
 *   <li>The client agent is the token's {@code azp} under the services system, with that name as its
 *       display, which HAPI blanks when no network address is recorded (HAPI #7917). Its
 *       {@code network}, which the profiles require, carries only a data-absent-reason, because HAPI
 *       types it as an IP address even when no address was recorded.
 *   <li>The server agent and {@code source.observer} carry this server's identity.
 *   <li>The user agent follows the request's {@link ActingIdentity}: removed when no person acted, and
 *       reduced to a data-absent-reason when a person may have acted but no identity reached us.
 * </ul>
 *
 * <p>HAPI adds the agents in a fixed order, client, server, user, so they are found by position.
 * Their codes can't identify them, because the codes are what is being corrected.
 */
final class BalpEventShaper {

	static final String SERVICES_SYSTEM = "https://elimu.io/systems/services";
	static final String DCM_SYSTEM = "http://dicom.nema.org/resources/ontology/DCM";
	static final String DESTINATION_ROLE_ID = "110152";
	static final String SOURCE_ROLE_ID = "110153";
	static final String DATA_ABSENT_REASON = "http://hl7.org/fhir/StructureDefinition/data-absent-reason";
	static final String UNKNOWN = "unknown";

	private static final int CLIENT = 0;
	private static final int SERVER = 1;
	private static final int USER = 2;
	private static final int HAPI_AGENT_COUNT = 3;

	private static final Set<String> READ_PROFILES =
			Set.of(BalpProfileEnum.BASIC_READ.getProfileUrl(), BalpProfileEnum.PATIENT_READ.getProfileUrl());

	private final String myServerIdentity;

	BalpEventShaper(String theServerIdentity) {
		myServerIdentity = theServerIdentity;
	}

	/**
	 * Shapes the event in place.
	 *
	 * @return false, leaving the event unchanged, when its agents are not the three HAPI builds
	 */
	boolean shape(AuditEvent theEvent, RequestDetails theRequest) {
		List<AuditEventAgentComponent> agents = theEvent.getAgent();
		if (agents.size() != HAPI_AGENT_COUNT) {
			return false;
		}
		AuditEventAgentComponent client = agents.get(CLIENT);
		AuditEventAgentComponent server = agents.get(SERVER);
		AuditEventAgentComponent user = agents.get(USER);

		if (isRead(theEvent)) {
			setRole(client, DESTINATION_ROLE_ID, "Destination Role ID");
			setRole(server, SOURCE_ROLE_ID, "Source Role ID");
		}
		shapeClient(client, CallingClient.from(theRequest));
		server.getWho().setIdentifier(serviceIdentifier(myServerIdentity));
		theEvent.getSource().getObserver().setIdentifier(serviceIdentifier(myServerIdentity));
		shapeUser(theEvent, user, ActingIdentity.from(theRequest));
		return true;
	}

	private static boolean isRead(AuditEvent theEvent) {
		return theEvent.getMeta().getProfile().stream().anyMatch(p -> READ_PROFILES.contains(p.getValue()));
	}

	private static void setRole(AuditEventAgentComponent theAgent, String theCode, String theDisplay) {
		theAgent.setType(new CodeableConcept(new Coding(DCM_SYSTEM, theCode, theDisplay)));
	}

	private static void shapeClient(AuditEventAgentComponent theClient, String theAzp) {
		AuditEventAgentNetworkComponent network = new AuditEventAgentNetworkComponent();
		network.addExtension(DATA_ABSENT_REASON, new CodeType(UNKNOWN));
		theClient.setNetwork(network);
		if (theAzp == null) {
			theClient.getWho().setIdentifier(new Identifier().setValue(UNKNOWN));
			return;
		}
		theClient.getWho().setIdentifier(serviceIdentifier(theAzp)).setDisplay(theAzp);
	}

	/**
	 * A practitioner or patient agent is already set by the context services, so only the states with
	 * no person change it.
	 */
	private static void shapeUser(AuditEvent theEvent, AuditEventAgentComponent theUser, ActingIdentity theIdentity) {
		switch (theIdentity.getState()) {
			case NO_PERSON -> theEvent.getAgent().remove(theUser);
			case LOST -> {
				Reference who = new Reference();
				who.addExtension(DATA_ABSENT_REASON, new CodeType(UNKNOWN));
				theUser.setWho(who).setRequestor(true);
			}
			default -> {}
		}
	}

	private static Identifier serviceIdentifier(String theValue) {
		return new Identifier().setSystem(SERVICES_SYSTEM).setValue(theValue);
	}
}
