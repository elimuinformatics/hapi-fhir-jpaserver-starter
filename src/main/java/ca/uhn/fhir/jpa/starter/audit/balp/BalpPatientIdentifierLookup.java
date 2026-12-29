package ca.uhn.fhir.jpa.starter.audit.balp;

import java.util.ArrayList;
import java.util.List;

import org.hl7.fhir.r4.model.AuditEvent;
import org.hl7.fhir.r4.model.AuditEvent.AuditEventEntityComponent;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Patient;

import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.api.dao.IFhirResourceDao;
import ca.uhn.fhir.model.api.ResourceMetadataKeyEnum;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.storage.interceptor.balp.BalpConstants;

/**
 * Adds the EHR patient id to an event's Patient entity, so that a search by either of the patient's
 * ids finds the event (one-pager, Patient Identity).
 *
 * <p>The EHR id is the Patient's {@code fhir-resource-id} identifier, and the entity gets only its
 * {@code system} and {@code value}, the same form {@code audit-api} writes. Only a Patient on this
 * server, in the request's partition, is looked up. A Patient without that identifier leaves the
 * entity with its reference only.
 */
class BalpPatientIdentifierLookup {

	static final String IDENTIFIER_TYPE_SYSTEM = "http://elimu.io/identifier";
	static final String FHIR_RESOURCE_ID = "fhir-resource-id";
	private static final String PATIENT = "Patient";

	private final DaoRegistry myDaoRegistry;

	BalpPatientIdentifierLookup(DaoRegistry theDaoRegistry) {
		myDaoRegistry = theDaoRegistry;
	}

	static boolean hasPatientEntity(AuditEvent theEvent) {
		return theEvent.getEntity().stream().anyMatch(BalpPatientIdentifierLookup::isPatientEntity);
	}

	/** A Patient entity whose reference points at a Patient on this server. */
	record LocalPatient(AuditEventEntityComponent entity, IdType patientId) {}

	/**
	 * The Patient entities that still need the EHR id and reference a Patient on this server. Each is
	 * looked up on its own by {@link #ehrIdentifier}, so one that fails costs only its own id.
	 *
	 * @param theServerBase the request's server base, tenant included, which every reference to a
	 *     resource on this server starts with
	 */
	static List<LocalPatient> localPatients(AuditEvent theEvent, String theServerBase) {
		List<LocalPatient> result = new ArrayList<>();
		for (AuditEventEntityComponent entity : theEvent.getEntity()) {
			if (!isPatientEntity(entity) || entity.getWhat().hasIdentifier() || !entity.getWhat().hasReference()) {
				continue;
			}
			IdType reference = new IdType(entity.getWhat().getReference());
			if (PATIENT.equals(reference.getResourceType()) && theServerBase.equals(reference.getBaseUrl())) {
				result.add(new LocalPatient(entity, new IdType(PATIENT, reference.getIdPart())));
			}
		}
		return result;
	}

	/**
	 * The EHR id of the Patient's current content, or for a deleted Patient of its last version before
	 * the delete; null when that content has no EHR id.
	 *
	 * <p>Throws {@link ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException} when the Patient is
	 * not stored, or when the version walk reaches a version that was expunged. The caller runs each
	 * call in a transaction of its own and catches outside it, because the exception marks the
	 * transaction rollback-only. The read allows a deleted result so that a deleted Patient does not
	 * throw.
	 *
	 * @param theRequest a system request in the event's partition
	 */
	Identifier ehrIdentifier(IdType thePatientId, RequestDetails theRequest) {
		Patient patient = lastContent(thePatientId, theRequest);
		return patient == null ? null : ehrIdentifier(patient);
	}

	private Patient lastContent(IdType theId, RequestDetails theRequest) {
		IFhirResourceDao<Patient> dao = myDaoRegistry.getResourceDao(Patient.class);
		Patient current = dao.read(theId, theRequest, true);
		if (!isDeleted(current)) {
			return current;
		}
		Long version = current == null ? null : current.getIdElement().getVersionIdPartAsLong();
		for (long prior = version == null ? 0 : version - 1; prior >= 1; prior--) {
			Patient candidate = dao.read(theId.withVersion(Long.toString(prior)), theRequest, true);
			if (!isDeleted(candidate)) {
				return candidate;
			}
		}
		return null;
	}

	private static boolean isDeleted(Patient thePatient) {
		return thePatient == null || ResourceMetadataKeyEnum.DELETED_AT.get(thePatient) != null;
	}

	static Identifier ehrIdentifier(Patient thePatient) {
		for (Identifier identifier : thePatient.getIdentifier()) {
			if (identifier.hasValue() && isFhirResourceId(identifier)) {
				return new Identifier().setSystem(identifier.getSystem()).setValue(identifier.getValue());
			}
		}
		return null;
	}

	private static boolean isFhirResourceId(Identifier theIdentifier) {
		for (Coding coding : theIdentifier.getType().getCoding()) {
			if (IDENTIFIER_TYPE_SYSTEM.equals(coding.getSystem()) && FHIR_RESOURCE_ID.equals(coding.getCode())) {
				return true;
			}
		}
		return false;
	}

	private static boolean isPatientEntity(AuditEventEntityComponent theEntity) {
		Coding role = theEntity.getRole();
		return BalpConstants.CS_OBJECT_ROLE.equals(role.getSystem())
				&& BalpConstants.CS_OBJECT_ROLE_1_PATIENT.equals(role.getCode());
	}
}
