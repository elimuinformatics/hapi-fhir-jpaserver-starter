package ca.uhn.fhir.jpa.starter.audit.balp;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ca.uhn.fhir.interceptor.model.RequestPartitionId;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.dao.tx.IHapiTransactionService;
import ca.uhn.fhir.jpa.entity.Search;
import ca.uhn.fhir.jpa.search.cache.ISearchCacheSvc;
import ca.uhn.fhir.rest.api.Constants;
import ca.uhn.fhir.rest.api.RestOperationTypeEnum;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.api.server.SystemRequestDetails;
import ca.uhn.fhir.storage.interceptor.balp.IBalpAuditEventSink;
import org.hl7.fhir.r4.model.AuditEvent;
import org.hl7.fhir.r4.model.AuditEvent.AuditEventEntityComponent;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.IdType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Stores each BALP event through the {@code AuditEvent} DAO, in the partition of the request it
 * audits.
 *
 * <ul>
 *   <li>Events about {@code AuditEvent} itself are dropped, so reading the audit trail does not grow
 *       it, and the sink's own writes carry {@link #INTERNAL_WRITE}. That includes later pages of an
 *       {@code AuditEvent} search, which are told apart by the stored search's resource type.
 *   <li>Query events lose {@code entity.description} and {@code entity.query}, which hold the raw
 *       search URL and so can hold names or birth dates.
 *   <li>The write never fails the client's request. HAPI calls the sink for creates, updates and
 *       deletes from a pre-commit hook, inside the client's transaction. The event is written after
 *       that transaction commits, in a transaction of its own: a failed write inside the client's
 *       transaction would mark it rollback-only, and the resource the event references is not visible
 *       to another transaction until it commits.
 * </ul>
 */
public class BalpAuditEventSink implements IBalpAuditEventSink {

	/** User-data key set on the request the sink writes with. */
	public static final String INTERNAL_WRITE = BalpAuditEventSink.class.getName() + ".internalWrite";

	static final String AUDIT_EVENT = "AuditEvent";
	private static final String OBJECT_ROLE_SYSTEM = "http://terminology.hl7.org/CodeSystem/object-role";
	private static final String OBJECT_ROLE_QUERY = "24";
	private static final Pattern HAPI_ERROR_CODE = Pattern.compile("^(HAPI-\\d+)");

	private static final Logger ourLog = LoggerFactory.getLogger(BalpAuditEventSink.class);

	private final DaoRegistry myDaoRegistry;
	private final IHapiTransactionService myTransactionService;
	private final ISearchCacheSvc mySearchCacheSvc;

	public BalpAuditEventSink(
			DaoRegistry theDaoRegistry,
			IHapiTransactionService theTransactionService,
			ISearchCacheSvc theSearchCacheSvc) {
		myDaoRegistry = theDaoRegistry;
		myTransactionService = theTransactionService;
		mySearchCacheSvc = theSearchCacheSvc;
	}

	@Override
	public void recordAuditEvent(AuditEvent theAuditEvent) {
		RequestDetails request = BalpRequestContext.take();
		String tenant = request == null ? null : request.getTenantId();
		try {
			if (request == null) {
				ourLog.error("Dropped a BALP AuditEvent ({}): no request context", subtype(theAuditEvent));
				return;
			}
			if (isAboutAuditEvents(request, theAuditEvent) || request.getUserData().containsKey(INTERNAL_WRITE)) {
				return;
			}
			stripQueryText(theAuditEvent);

			if (TransactionSynchronizationManager.isSynchronizationActive()) {
				TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
					@Override
					public void afterCommit() {
						persistQuietly(theAuditEvent, tenant);
					}
				});
			} else {
				persistQuietly(theAuditEvent, tenant);
			}
		} catch (RuntimeException e) {
			logFailure(e, theAuditEvent, tenant);
		}
	}

	private void persistQuietly(AuditEvent theAuditEvent, String theTenant) {
		try {
			persist(theAuditEvent, theTenant);
		} catch (RuntimeException e) {
			logFailure(e, theAuditEvent, theTenant);
		}
	}

	private void persist(AuditEvent theAuditEvent, String theTenant) {
		SystemRequestDetails request = theTenant == null
				? new SystemRequestDetails()
				: SystemRequestDetails.forRequestPartitionId(partitionOf(theTenant));
		request.getUserData().put(INTERNAL_WRITE, Boolean.TRUE);
		myTransactionService
				.withRequest(request)
				.withPropagation(Propagation.REQUIRES_NEW)
				.execute(() -> myDaoRegistry.getResourceDao(AuditEvent.class).create(theAuditEvent, request));
	}

	private static RequestPartitionId partitionOf(String theTenant) {
		return theTenant == null ? RequestPartitionId.defaultPartition() : RequestPartitionId.fromPartitionName(theTenant);
	}

	private boolean isAboutAuditEvents(RequestDetails theRequest, AuditEvent theAuditEvent) {
		if (AUDIT_EVENT.equals(theRequest.getResourceName())) {
			return true;
		}
		if (isPageOfAuditEventSearch(theRequest)) {
			return true;
		}
		// A transaction bundle has no resource name, so also check what the event is about.
		for (AuditEventEntityComponent entity : theAuditEvent.getEntity()) {
			String reference = entity.getWhat().getReference();
			if (reference != null && AUDIT_EVENT.equals(new IdType(reference).getResourceType())) {
				return true;
			}
		}
		return false;
	}

	/**
	 * A {@code _getpages} request has no resource name, and its event references neither the search's
	 * type nor the resources on the page, so the stored search is the only place its type is recorded.
	 */
	private boolean isPageOfAuditEventSearch(RequestDetails theRequest) {
		if (theRequest.getRestOperationType() != RestOperationTypeEnum.GET_PAGE) {
			return false;
		}
		String[] searchIds = theRequest.getParameters().get(Constants.PARAM_PAGINGACTION);
		if (searchIds == null || searchIds.length == 0 || searchIds[0] == null || searchIds[0].isBlank()) {
			return false;
		}
		Optional<Search> search = mySearchCacheSvc.fetchByUuid(searchIds[0], partitionOf(theRequest.getTenantId()));
		return search.map(s -> AUDIT_EVENT.equals(s.getResourceType())).orElse(false);
	}

	static void stripQueryText(AuditEvent theAuditEvent) {
		for (AuditEventEntityComponent entity : theAuditEvent.getEntity()) {
			Coding role = entity.getRole();
			boolean queryEntity = OBJECT_ROLE_SYSTEM.equals(role.getSystem()) && OBJECT_ROLE_QUERY.equals(role.getCode());
			if (queryEntity || entity.hasQuery() || entity.hasDescription()) {
				entity.setDescription(null);
				entity.setQueryElement(null);
			}
		}
	}

	// Logs no resource content: an exception message can quote references or search parameters, so
	// only its class and HAPI error code are logged.
	private static void logFailure(RuntimeException theException, AuditEvent theAuditEvent, String theTenant) {
		ourLog.error(
				"Failed to store a BALP AuditEvent ({}) in partition {}: {}{}",
				subtype(theAuditEvent),
				theTenant,
				theException.getClass().getName(),
				hapiErrorCode(theException));
	}

	private static String subtype(AuditEvent theAuditEvent) {
		return theAuditEvent.getSubtypeFirstRep().getCode();
	}

	private static String hapiErrorCode(RuntimeException theException) {
		String message = theException.getMessage();
		if (message == null) {
			return "";
		}
		Matcher matcher = HAPI_ERROR_CODE.matcher(message);
		return matcher.find() ? " " + matcher.group(1) : "";
	}
}
