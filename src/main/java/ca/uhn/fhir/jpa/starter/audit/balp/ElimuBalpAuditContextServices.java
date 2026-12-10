package ca.uhn.fhir.jpa.starter.audit.balp;

import ca.uhn.fhir.jpa.starter.identity.ActingIdentity;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.storage.interceptor.balp.IBalpAuditContextServices;
import jakarta.annotation.Nonnull;
import org.hl7.fhir.instance.model.api.IBaseResource;
import org.hl7.fhir.instance.model.api.IIdType;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Reference;

/**
 * Supplies the request-dependent parts of each BALP event.
 *
 * <p>The agents here are the minimum needed for the event to be stored: the practitioner is an
 * identifier rather than a reference because the practitioner lives on the EHR, not on this server.
 * The full agent shape (client service, optional user, server identity) is set by the event sink when
 * event shaping is added.
 */
public class ElimuBalpAuditContextServices implements IBalpAuditContextServices {

	static final String UNKNOWN = "unknown";

	@Nonnull
	@Override
	public Reference getAgentClientWho(RequestDetails theRequestDetails) {
		// Called once for every event, immediately before the event reaches the sink.
		BalpRequestContext.set(theRequestDetails);
		return new Reference().setIdentifier(new Identifier().setValue(UNKNOWN));
	}

	@Nonnull
	@Override
	public Reference getAgentUserWho(RequestDetails theRequestDetails) {
		ActingIdentity identity = ActingIdentity.from(theRequestDetails);
		switch (identity.getState()) {
			case PRACTITIONER:
				return new Reference()
						.setIdentifier(new Identifier().setSystem(identity.getBaseUrl()).setValue(identity.getId()));
			case PATIENT:
				return new Reference(absolute(theRequestDetails, new IdType(identity.getReference())));
			default:
				return new Reference().setIdentifier(new Identifier().setValue(UNKNOWN));
		}
	}

	/**
	 * HAPI's default absolute reference without the version, such as
	 * {@code https://fhir-r4.elimuinformatics.com/baseR4/TENANT/Patient/123}. An absolute reference is
	 * stored as a URL rather than as a link, so deleting the resource is not refused. The default keeps
	 * the resource's version, and a search by the versionless URL would not find the event.
	 */
	@Override
	public String massageResourceIdForStorage(
			RequestDetails theRequestDetails, IBaseResource theResource, IIdType theResourceId) {
		return absolute(theRequestDetails, theResourceId);
	}

	private static String absolute(RequestDetails theRequestDetails, IIdType theResourceId) {
		return theResourceId
				.withServerBase(theRequestDetails.getFhirServerBase(), theResourceId.getResourceType())
				.toVersionless()
				.getValue();
	}

	/** An AWS-internal address identifies nothing useful, so none is recorded. */
	@Override
	public String getNetworkAddress(RequestDetails theRequestDetails) {
		return null;
	}
}
