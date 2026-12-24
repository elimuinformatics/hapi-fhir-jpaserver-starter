package ca.uhn.fhir.jpa.starter.interceptor;

import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.hl7.fhir.r4.model.AuditEvent;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.IdType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.auth0.jwt.JWT;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.google.common.base.Strings;

import ca.uhn.fhir.interceptor.api.Interceptor;
import ca.uhn.fhir.jpa.starter.AppProperties;
import ca.uhn.fhir.jpa.starter.identity.ActingIdentity;
import ca.uhn.fhir.jpa.starter.identity.CallingClient;
import ca.uhn.fhir.jpa.starter.identity.ActingIdentityResolver;
import ca.uhn.fhir.jpa.starter.util.OAuth2Helper;
import ca.uhn.fhir.rest.api.Constants;
import ca.uhn.fhir.rest.api.RequestTypeEnum;
import ca.uhn.fhir.rest.api.RestOperationTypeEnum;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.server.exceptions.AuthenticationException;
import ca.uhn.fhir.rest.server.interceptor.auth.AuthorizationInterceptor;
import ca.uhn.fhir.rest.server.interceptor.auth.IAuthRule;
import ca.uhn.fhir.rest.server.interceptor.auth.RuleBuilder;

@Interceptor
public class OAuthAuthorizationInterceptor extends AuthorizationInterceptor {
	private static final Logger logger = LoggerFactory.getLogger(OAuthAuthorizationInterceptor.class);
	private static final String PATIENT_RESOURCE = "Patient";
	private static final String AUDIT_EVENT_RESOURCE = "AuditEvent";
	private static final String SUBSCRIPTION_RESOURCE = "Subscription";
	private static final String SEARCH_PATH_SUFFIX = "/_search";
	private static final String PATIENT_CLAIM = "patient";
	// A Patient search by the audit role must name the patients it wants with one of these.
	private static final String ID_PARAM = "_id";
	private static final String IDENTIFIER_PARAM = "identifier";
	private static final Set<String> AUDIT_PATIENT_FILTER_PARAMS = Set.of(ID_PARAM, IDENTIFIER_PARAM);
	// The parameters audit-api sends when it looks up the Sapphire Patient behind an audited event, plus
	// the format ones. Matched exactly, so modifiers, chains, _has and _include/_revinclude are refused:
	// with them a search on Patient would reveal which patients have other resources the audit role
	// cannot read.
	private static final Set<String> AUDIT_PATIENT_SEARCH_PARAMS =
		Set.of("_id", "identifier", "_elements", "_count", Constants.PARAM_FORMAT, Constants.PARAM_PRETTY);
	private static final Set<RestOperationTypeEnum> AUDIT_PATIENT_OPERATIONS =
		Set.of(RestOperationTypeEnum.READ, RestOperationTypeEnum.SEARCH_TYPE);

	private final AppProperties config;

	public OAuthAuthorizationInterceptor(AppProperties config) {
		super();
		this.config = config;
	}

	@Override
	public List<IAuthRule> buildRuleList(RequestDetails theRequest) {
		if (!isOAuthEnabled()) {
			return authorizedRule();
		}

		try {
			if (theRequest.getRequestPath().endsWith(Constants.URL_TOKEN_METADATA)) {
				return unauthorizedRule();
			}

			if (isUsingOAuth(theRequest)) {
				return authorizeOAuth(theRequest);
			}
			logger.warn("Authorization failed - no authorization supplied");
		} catch (AuthenticationException e) {
			throw e;
		} catch (RuntimeException e) {
			logger.error("Unexpected exception during authorization", e);
		}

		throw new AuthenticationException("Missing or invalid authorization");
	}

	private boolean isUsingOAuth(RequestDetails theRequest) {
		return isOAuthEnabled() && OAuth2Helper.hasToken(theRequest);
	}

	private List<IAuthRule> authorizedRule() {
		return new RuleBuilder()
			.allowAll()
			.build();
	}

	private List<IAuthRule> unauthorizedRule() {
		// By default, deny everything except the metadata request
		return new RuleBuilder()
			.allow().metadata().andThen()
			.denyAll()
			.build();
	}

	private List<IAuthRule> authorizeOAuth(RequestDetails theRequest) throws AuthenticationException {
		logger.info("Authorizing via OAuth2");
		String token = OAuth2Helper.getToken(theRequest);
		try {
			DecodedJWT jwt = JWT.decode(token);
			String jwksUrl = config.getOauth().getJwks_url();
			OAuth2Helper.verify(jwt, jwksUrl, config.getOauth().getIssuer());
			resolveActingIdentity(theRequest, jwt);
			CallingClient.store(theRequest, OAuth2Helper.getClaimAsString(jwt, "azp"));

			List<String> clientRoles = OAuth2Helper.getClientRoles(jwt, getOAuthClientId());
			if (clientRoles.isEmpty()) {
				logger.warn("Authorization failure - token doesn't have any client roles");
				return unauthorizedRule();
			}

			// Admin and user roles can access resources other than AuditEvent and Subscription, but only
			// admin may DELETE. If a patient claim exists, both roles are still constrained to the patient
			// compartment. The audit role can also read and search Patient, and nothing else outside
			// AuditEvent.
			if (theRequest.getRequestType() == RequestTypeEnum.DELETE
					&& !clientRoles.contains(getOAuthAdminRole())) {
				logger.warn("Authorization failure - token doesn't have the admin role required for delete");
				return unauthorizedRule();
			}

			if (isAuditEventRequest(theRequest)) {
				return authorizeAuditEventRequest(theRequest, clientRoles);
			}

			if (isSubscriptionRequest(theRequest)) {
				return authorizeSubscriptionRequest(clientRoles);
			}

			if (clientRoles.contains(getOAuthAdminRole()) || clientRoles.contains(getOAuthUserRole())) {

				String patientId = OAuth2Helper.getClaimAsString(jwt, PATIENT_CLAIM);
				if (Strings.isNullOrEmpty(patientId)) {
					logger.debug("No patient claim specified in authorization token");
					return authorizedRule();
				} else {
					logger.debug("Patient claim specified in in authorization token; will use patient compartment rules");
					return authorizedInPatientCompartmentRule(theRequest, patientId);
				}
			}

			if (hasAuditRole(clientRoles) && PATIENT_RESOURCE.equals(theRequest.getResourceName())) {
				return authorizeAuditPatientRequest(theRequest, jwt);
			}

			logger.warn("Authorization failure - token doesn't have the required client roles");
			return unauthorizedRule();
		} catch (GeneralSecurityException e) {
			logger.warn("Authentication failure - unable to verify token signature", e);
			throw new AuthenticationException("Invalid authorization header: token verification failed - " + e.getMessage(), e);
		} catch (RuntimeException e) {
			logger.warn("Authentication failure - unable to decode token", e);
			throw new AuthenticationException("Invalid authorization header: token parsing failed - " + e.getMessage(), e);
		}
	}

	private void resolveActingIdentity(RequestDetails theRequest, DecodedJWT jwt) {
		Map<Object, Object> userData = theRequest.getUserData();
		if (userData.containsKey(ActingIdentity.USER_DATA_KEY)) {
			return;
		}
		ActingIdentity identity;
		try {
			identity = ActingIdentityResolver.resolve(jwt, theRequest.getHeader(ActingIdentityResolver.HEADER),
				config.getOauth().getIdentity_header_clients());
		} catch (RuntimeException e) {
			logger.warn("Unable to resolve the acting identity; recording it as lost", e);
			identity = ActingIdentity.LOST;
		}
		userData.put(ActingIdentity.USER_DATA_KEY, identity);
	}

	private List<IAuthRule> authorizeAuditEventRequest(RequestDetails theRequest, List<String> clientRoles) {
		RequestTypeEnum requestType = theRequest.getRequestType();
		boolean isPostSearch = isPostSearchRequest(theRequest);
		boolean hasAdminRole = clientRoles.contains(getOAuthAdminRole());
		boolean hasAuditRole = hasAuditRole(clientRoles);
		if (requestType == RequestTypeEnum.POST && !isPostSearch) {
			if (clientRoles.contains(getOAuthUserRole()) || hasAdminRole || hasAuditRole) {
				return isTransactionRequest(theRequest) ? auditEventTransactionRule() : authorizedRule();
			}
			logger.warn("Authorization failure - token doesn't have a permitted role for AuditEvent create");
			return unauthorizedRule();
		}

		if (requestType == RequestTypeEnum.GET || isPostSearch) {
			if (hasAdminRole || hasAuditRole) {
				return authorizedRule();
			}

			logger.warn("Authorization failure - token doesn't have a role required for AuditEvent read/search");
			return unauthorizedRule();
		}

		logger.warn("Authorization failure - disallowed AuditEvent request type: {}", requestType);
		return unauthorizedRule();
	}

	// audit-api looks up the Sapphire Patient for each audited event, by _id or by its fhir-resource-id
	// identifier, to record both of the patient's identities. The checks here limit which requests the
	// role may make; the rule list is a second layer, because HAPI checks every resource in the response
	// against it, so a request that would return any other type is refused.
	private List<IAuthRule> authorizeAuditPatientRequest(RequestDetails theRequest, DecodedJWT jwt) {
		// The user and admin branch confines a token with a patient claim to that patient's compartment;
		// this branch would let it read every Patient, so it refuses such a token instead.
		if (!Strings.isNullOrEmpty(OAuth2Helper.getClaimAsString(jwt, PATIENT_CLAIM))) {
			logger.warn("Authorization failure - the audit role may not read Patient with a patient claim");
			return unauthorizedRule();
		}

		RestOperationTypeEnum operation = theRequest.getRestOperationType();
		if (!AUDIT_PATIENT_OPERATIONS.contains(operation)) {
			logger.warn("Authorization failure - the audit role may only read or search Patient, not {}", operation);
			return unauthorizedRule();
		}

		Map<String, String[]> parameters = theRequest.getParameters();
		if (parameters != null) {
			for (String name : parameters.keySet()) {
				if (!AUDIT_PATIENT_SEARCH_PARAMS.contains(name)) {
					logger.warn("Authorization failure - the audit role may not use the Patient search parameter {}", name);
					return unauthorizedRule();
				}
			}
		}

		// Without a filter, a search such as Patient?_count=200&_elements=identifier would list the
		// identifiers of every patient on the server.
		if (operation == RestOperationTypeEnum.SEARCH_TYPE && !hasAuditPatientFilter(parameters)) {
			logger.warn("Authorization failure - an audit role Patient search must filter by _id or identifier");
			return unauthorizedRule();
		}
		return auditPatientReadRule();
	}

	// Repeated parameters are ANDed, so one value that names patients is enough to narrow the search.
	private static boolean hasAuditPatientFilter(Map<String, String[]> parameters) {
		if (parameters == null) {
			return false;
		}
		for (String name : AUDIT_PATIENT_FILTER_PARAMS) {
			String[] values = parameters.get(name);
			if (values == null) {
				continue;
			}
			for (String value : values) {
				if (namesOnlyPatients(name, value)) {
					return true;
				}
			}
		}
		return false;
	}

	// The comma-separated tokens of one value are ORed, so the value narrows the search only when every
	// token does. An identifier token with nothing after its last "|", such as "system|", matches every
	// identifier in that system.
	private static boolean namesOnlyPatients(String name, String value) {
		if (value == null) {
			return false;
		}
		for (String token : splitOnUnescaped(value, ',')) {
			String code = IDENTIFIER_PARAM.equals(name) ? afterLastUnescaped(token, '|') : token;
			if (code.isBlank()) {
				return false;
			}
		}
		return true;
	}

	// FHIR search values escape a literal delimiter with a backslash.
	private static List<String> splitOnUnescaped(String value, char delimiter) {
		List<String> tokens = new ArrayList<>();
		StringBuilder token = new StringBuilder();
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c == '\\' && i + 1 < value.length()) {
				token.append(c).append(value.charAt(++i));
			} else if (c == delimiter) {
				tokens.add(token.toString());
				token.setLength(0);
			} else {
				token.append(c);
			}
		}
		tokens.add(token.toString());
		return tokens;
	}

	private static String afterLastUnescaped(String token, char delimiter) {
		List<String> parts = splitOnUnescaped(token, delimiter);
		return parts.get(parts.size() - 1);
	}

	private List<IAuthRule> auditPatientReadRule() {
		return new RuleBuilder()
			.allow().read().resourcesOfType(PATIENT_RESOURCE).withAnyId().andThen()
			.denyAll()
			.build();
	}

	// Admin on every request type, not just the reads. channel.header carries the shared secret that
	// authenticates HAPI's rest-hook callback and the server echoes it back on read; channel.endpoint
	// decides where HAPI sends the matching resources, so a non-admin could register one that sends
	// them to a server of their own choosing, without ever reading that secret. The cost is that
	// analytics-services' register-subscription.sh needs an admin token to register, not only to
	// read back.
	private List<IAuthRule> authorizeSubscriptionRequest(List<String> clientRoles) {
		if (clientRoles.contains(getOAuthAdminRole())) {
			return authorizedRule();
		}

		logger.warn("Authorization failure - token doesn't have the admin role required for Subscription");
		return unauthorizedRule();
	}

	// audit-api writes the events of one data-access request as a single transaction so they are
	// stored together or not at all. A transaction counts as an AuditEvent request only when every
	// entry is an AuditEvent create, so a role gains nothing beyond what it already has on
	// POST /AuditEvent. The bundle is checked here because andApplyNormalRules() checks the writes in
	// a transaction but does not apply read rules to its GET entries, which would otherwise let the
	// audit role read any resource. The rule list below still checks each write entry as a second layer.
	private boolean isAuditEventCreateOnlyBundle(RequestDetails theRequest) {
		if (!(theRequest.getResource() instanceof Bundle bundle) || bundle.getEntry().isEmpty()) {
			return false;
		}
		for (Bundle.BundleEntryComponent entry : bundle.getEntry()) {
			if (entry.getRequest().getMethod() != Bundle.HTTPVerb.POST
					|| !AUDIT_EVENT_RESOURCE.equals(entry.getRequest().getUrl())
					|| !(entry.getResource() instanceof AuditEvent)) {
				return false;
			}
		}
		return true;
	}

	private List<IAuthRule> auditEventTransactionRule() {
		return new RuleBuilder()
			.allow().transaction().withAnyOperation().andApplyNormalRules().andThen()
			.allow().create().resourcesOfType(AUDIT_EVENT_RESOURCE).withAnyId().andThen()
			// With Prefer: return=representation the response carries the created AuditEvents, and HAPI
			// checks each as a read after the commit. The role can already read AuditEvent.
			.allow().read().resourcesOfType(AUDIT_EVENT_RESOURCE).withAnyId().andThen()
			.denyAll()
			.build();
	}

	private boolean isTransactionRequest(RequestDetails theRequest) {
		return theRequest.getRestOperationType() == RestOperationTypeEnum.TRANSACTION;
	}

	private boolean hasAuditRole(List<String> clientRoles) {
		String auditRole = getOAuthAuditRole();
		return !Strings.isNullOrEmpty(auditRole) && clientRoles.contains(auditRole);
	}

	// A transaction is posted to the server base, so it carries no resource name.
	private boolean isAuditEventRequest(RequestDetails theRequest) {
		return AUDIT_EVENT_RESOURCE.equalsIgnoreCase(theRequest.getResourceName())
			|| (isTransactionRequest(theRequest) && isAuditEventCreateOnlyBundle(theRequest));
	}

	private boolean isSubscriptionRequest(RequestDetails theRequest) {
		return SUBSCRIPTION_RESOURCE.equalsIgnoreCase(theRequest.getResourceName());
	}

	private boolean isPostSearchRequest(RequestDetails theRequest) {
		String requestPath = theRequest.getRequestPath();
		return theRequest.getRequestType() == RequestTypeEnum.POST
			&& requestPath != null
			&& requestPath.endsWith(SEARCH_PATH_SUFFIX);
	}

	private List<IAuthRule> authorizedInPatientCompartmentRule(RequestDetails theRequestDetails, String patientId) {
		if (OAuth2Helper.canBeInPatientCompartment(theRequestDetails.getResourceName())) {
			IdType patientIdType = new IdType(PATIENT_RESOURCE, patientId);
			return new RuleBuilder()
				.allow().read().allResources().inCompartment(PATIENT_RESOURCE, patientIdType).andThen()
				.allow().patch().allRequests().andThen()
				.allow().write().allResources().inCompartment(PATIENT_RESOURCE, patientIdType).andThen()
				.allow().delete().allResources().inCompartment(PATIENT_RESOURCE, patientIdType).andThen()
				.allow().transaction().withAnyOperation().andApplyNormalRules().andThen()
				.denyAll()
				.build();
		}
		return authorizedRule();
	}

	private boolean isOAuthEnabled() {
		return config.getOauth().getEnabled();
	}

	private String getOAuthClientId() {
		return config.getOauth().getClient_id();
	}

	private String getOAuthUserRole() {
		return config.getOauth().getUser_role();
	}

	private String getOAuthAdminRole() {
		return config.getOauth().getAdmin_role();
	}

	private String getOAuthAuditRole() {
		return config.getOauth().getAudit_role();
	}
}
