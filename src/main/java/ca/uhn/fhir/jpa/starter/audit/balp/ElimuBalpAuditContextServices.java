package ca.uhn.fhir.jpa.starter.audit.balp;

import ca.uhn.fhir.jpa.starter.identity.ActingIdentity;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.storage.interceptor.balp.IBalpAuditContextServices;
import jakarta.annotation.Nonnull;
import org.hl7.fhir.instance.model.api.IBaseResource;
import org.hl7.fhir.instance.model.api.IIdType;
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
				return new Reference(identity.getReference());
			default:
				return new Reference().setIdentifier(new Identifier().setValue(UNKNOWN));
		}
	}

	/**
	 * A relative reference such as {@code Patient/123}. HAPI's default is absolute, prefixed with the
	 * server base, which this server rejects as an external reference. The event is stored in the same
	 * partition as the resource, so the relative form resolves.
	 */
	@Override
	public String massageResourceIdForStorage(
			RequestDetails theRequestDetails, IBaseResource theResource, IIdType theResourceId) {
		return theResourceId.toUnqualifiedVersionless().getValue();
	}

	/** An AWS-internal address identifies nothing useful, so none is recorded. */
	@Override
	public String getNetworkAddress(RequestDetails theRequestDetails) {
		return null;
	}
}
