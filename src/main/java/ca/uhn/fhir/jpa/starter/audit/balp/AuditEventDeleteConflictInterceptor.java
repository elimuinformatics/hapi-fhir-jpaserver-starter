package ca.uhn.fhir.jpa.starter.audit.balp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import ca.uhn.fhir.interceptor.api.Hook;
import ca.uhn.fhir.interceptor.api.Pointcut;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.api.model.DeleteConflict;
import ca.uhn.fhir.jpa.api.model.DeleteConflictList;
import ca.uhn.fhir.jpa.interceptor.CascadingDeleteInterceptor;
import ca.uhn.fhir.jpa.model.cross.IBasePersistedResource;
import ca.uhn.fhir.jpa.model.entity.ResourceLink;
import ca.uhn.fhir.jpa.model.entity.ResourceTable;
import ca.uhn.fhir.model.primitive.IdDt;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lets a resource be deleted when the only references to it come from {@code AuditEvent}s.
 *
 * <p>A BALP event references the resource it audits and that resource's patient, so with referential
 * integrity on delete an audited resource could never be deleted again. Audit records must outlive
 * the data they describe, so a reference from an {@code AuditEvent} is not a conflict. A reference
 * from any other resource still is.
 *
 * <p>HAPI's {@code OverridePathBasedReferentialIntegrityForDeletesInterceptor} is not used. It ignores
 * every conflict on a target once one path matches, and HAPI's first conflict query reads a single
 * link, so a Patient referenced by both an {@code AuditEvent} and an Observation could be deleted and
 * leave the Observation pointing at nothing. This hook drops the {@code AuditEvent} conflicts and then
 * looks for any other reference itself.
 *
 * <p>It runs before {@link CascadingDeleteInterceptor}, so a cascading delete never deletes the audit
 * trail either.
 */
public class AuditEventDeleteConflictInterceptor {

	private static final Logger ourLog = LoggerFactory.getLogger(AuditEventDeleteConflictInterceptor.class);
	private static final int PAGE_SIZE = 100;
	private static final String OTHER_REFERENCES = "SELECT l FROM ResourceLink l"
			+ " WHERE l.myTargetResource.myPid = :target_pid AND l.myTargetResourceVersion IS NULL"
			+ " AND l.mySourceResourceType <> :audit_event ORDER BY l.myId";

	private final DaoRegistry myDaoRegistry;
	private final EntityManager myEntityManager;

	public AuditEventDeleteConflictInterceptor(DaoRegistry theDaoRegistry, EntityManager theEntityManager) {
		myDaoRegistry = theDaoRegistry;
		myEntityManager = theEntityManager;
	}

	@Hook(
			value = Pointcut.STORAGE_PRESTORAGE_DELETE_CONFLICTS,
			order = CascadingDeleteInterceptor.OVERRIDE_PATH_BASED_REF_INTEGRITY_INTERCEPTOR_ORDER)
	public void handleDeleteConflicts(DeleteConflictList theConflicts, RequestDetails theRequest) {
		Map<String, IdDt> auditedTargets = new LinkedHashMap<>();
		for (DeleteConflict conflict : theConflicts) {
			if (isFromAuditEvent(conflict)) {
				IdDt target = conflict.getTargetId();
				auditedTargets.put(target.toUnqualifiedVersionless().getValue(), target);
			}
		}
		if (auditedTargets.isEmpty()) {
			return;
		}

		// Look up every replacement before changing the list, so a failed lookup leaves the original
		// conflicts in place and the delete is refused rather than allowed.
		Map<String, DeleteConflict> otherConflicts = new LinkedHashMap<>();
		try {
			for (Map.Entry<String, IdDt> target : auditedTargets.entrySet()) {
				if (!hasOtherConflict(theConflicts, target.getKey())) {
					DeleteConflict other = findOtherReference(theConflicts, target.getValue(), theRequest);
					if (other != null) {
						otherConflicts.put(target.getKey(), other);
					}
				}
			}
		} catch (RuntimeException e) {
			ourLog.error(
					"Could not check references to {} for a delete; keeping its AuditEvent conflicts: {}",
					auditedTargets.keySet(),
					e.getClass().getName());
			return;
		}

		theConflicts.removeIf(AuditEventDeleteConflictInterceptor::isFromAuditEvent);
		otherConflicts.values().forEach(theConflicts::add);
	}

	private static boolean isFromAuditEvent(DeleteConflict theConflict) {
		return ElimuBalpAuditEventSink.AUDIT_EVENT.equals(theConflict.getSourceId().getResourceType());
	}

	private static boolean hasOtherConflict(DeleteConflictList theConflicts, String theTarget) {
		for (DeleteConflict conflict : theConflicts) {
			if (!isFromAuditEvent(conflict)
					&& theTarget.equals(conflict.getTargetId().toUnqualifiedVersionless().getValue())) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Returns a conflict for the first reference to the target from a resource other than an {@code
	 * AuditEvent}, or null if there is none. A reference between two resources that are both being
	 * deleted in this transaction is skipped, as HAPI skips it.
	 */
	private DeleteConflict findOtherReference(DeleteConflictList theConflicts, IdDt theTarget, RequestDetails theRequest) {
		IBasePersistedResource<?> entity =
				myDaoRegistry.getResourceDao(theTarget.getResourceType()).readEntity(theTarget.toVersionless(), theRequest);
		if (!(entity instanceof ResourceTable)) {
			throw new IllegalStateException("Expected a ResourceTable for " + theTarget.getResourceType());
		}
		boolean targetMarked = theConflicts.isResourceIdMarkedForDeletion(theTarget);

		TypedQuery<ResourceLink> query = myEntityManager.createQuery(OTHER_REFERENCES, ResourceLink.class);
		query.setParameter("target_pid", ((ResourceTable) entity).getId());
		query.setParameter("audit_event", ElimuBalpAuditEventSink.AUDIT_EVENT);
		for (int first = 0; ; first += PAGE_SIZE) {
			List<ResourceLink> page =
					query.setFirstResult(first).setMaxResults(PAGE_SIZE).getResultList();
			for (ResourceLink link : page) {
				IdDt source = link.getSourceResource().getIdDt();
				if (targetMarked && theConflicts.isResourceIdMarkedForDeletion(source)) {
					continue;
				}
				return new DeleteConflict(source, link.getSourcePath(), theTarget);
			}
			if (page.size() < PAGE_SIZE) {
				return null;
			}
		}
	}
}
