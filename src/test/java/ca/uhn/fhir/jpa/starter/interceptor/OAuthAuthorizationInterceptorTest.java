package ca.uhn.fhir.jpa.starter.interceptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

import java.security.GeneralSecurityException;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.hl7.fhir.r4.model.AuditEvent;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Resource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.http.HttpHeaders;

import com.auth0.jwt.JWT;
import com.auth0.jwt.interfaces.DecodedJWT;

import ca.uhn.fhir.jpa.starter.AppProperties;
import ca.uhn.fhir.jpa.starter.identity.ActingIdentity;
import ca.uhn.fhir.jpa.starter.identity.ActingIdentityResolver;
import ca.uhn.fhir.jpa.starter.identity.CallingClient;
import ca.uhn.fhir.jpa.starter.util.OAuth2Helper;
import ca.uhn.fhir.rest.api.Constants;
import ca.uhn.fhir.rest.api.RequestTypeEnum;
import ca.uhn.fhir.rest.api.RestOperationTypeEnum;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.server.exceptions.AuthenticationException;
import ca.uhn.fhir.rest.server.interceptor.auth.IAuthRule;
import ca.uhn.fhir.rest.server.interceptor.auth.RuleBuilder;

class OAuthAuthorizationInterceptorTest {

	private static final String TEST_TOKEN = "test-token";

	private OAuthAuthorizationInterceptor myInterceptor;
	private RequestDetails myRequestDetails;
	private AppProperties myAppProperties;
	private DecodedJWT myDecodedJwt;

	@BeforeEach
	void setUp() {
		myAppProperties = new AppProperties();
		myAppProperties.getOauth().setEnabled(true);
		myAppProperties.getOauth().setClient_id("client-a");
		myAppProperties.getOauth().setUser_role("user-role");
		myAppProperties.getOauth().setAdmin_role("admin-role");
		myAppProperties.getOauth().setAudit_role("audit-api-role");
		myAppProperties.getOauth().setJwks_url("http://example.org/jwks");
		myAppProperties.getOauth().setIssuer("https://auth.example.com/auth/realms/product");

		myInterceptor = new OAuthAuthorizationInterceptor(myAppProperties);
		myRequestDetails = mock(RequestDetails.class);
		myDecodedJwt = mock(DecodedJWT.class);

		when(myRequestDetails.getRequestPath()).thenReturn("Patient/123");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.GET);
		when(myRequestDetails.getHeader(HttpHeaders.AUTHORIZATION)).thenReturn("Bearer " + TEST_TOKEN);
	}

	@Test
	void buildRuleList_oauthDisabled_allowsAll() {
		myAppProperties.getOauth().setEnabled(false);

		List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);

		assertRuleListMatches(rules, allowAllRules());
	}

	@Test
	void buildRuleList_missingAuthorization_throwsAuthenticationException() {
		when(myRequestDetails.getHeader(HttpHeaders.AUTHORIZATION)).thenReturn(null);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(false);

			assertThrows(AuthenticationException.class, () -> myInterceptor.buildRuleList(myRequestDetails));
		}
	}

	@Test
	void buildRuleList_tokenMetadataPath_isUnauthorized() {
		when(myRequestDetails.getRequestPath()).thenReturn("fhir/" + Constants.URL_TOKEN_METADATA);

		List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);

		assertRuleListMatches(rules, unauthorizedRules());
	}

	@Test
	void buildRuleList_unexpectedRuntimeInBuildRuleList_throwsAuthenticationException() {
		when(myRequestDetails.getRequestPath()).thenReturn(null);

		assertThrows(AuthenticationException.class, () -> myInterceptor.buildRuleList(myRequestDetails));
	}

	@Test
	void buildRuleList_noClientRoles_isUnauthorized() {
		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of());
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
			helperMock.verify(() -> OAuth2Helper.verify(myDecodedJwt, "http://example.org/jwks", "https://auth.example.com/auth/realms/product"), times(1));
			helperMock.verify(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a"), times(1));
		}
	}

	@Test
	void buildRuleList_deleteWithAdminRole_allowsAll() {
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.DELETE);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("admin-role"));
			helperMock.when(() -> OAuth2Helper.getClaimAsString(myDecodedJwt, "patient")).thenReturn(null);
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
			helperMock.verify(() -> OAuth2Helper.getClaimAsString(myDecodedJwt, "patient"), times(1));
		}
	}

	@Test
	void buildRuleList_deleteWithoutAdminRole_isUnauthorized() {
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.DELETE);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("user-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_unrelatedRole_isUnauthorized() {
		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("reporting-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_adminRoleNoPatientClaim_allowsAll() {
		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("admin-role"));
			helperMock.when(() -> OAuth2Helper.getClaimAsString(myDecodedJwt, "patient")).thenReturn(null);
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
		}
	}

	@Test
	void buildRuleList_auditEventPost_userRole_allowsAll() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.POST);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("user-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
		}
	}

	@Test
	void buildRuleList_auditEventPost_auditRole_allowsAll() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.POST);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("audit-api-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
		}
	}

	@Test
	void buildRuleList_auditEventPostSearch_userRole_isUnauthorized() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.POST);
		when(myRequestDetails.getRequestPath()).thenReturn("AuditEvent/_search");

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("user-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_auditEventPostSearch_adminRole_allowsAll() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.POST);
		when(myRequestDetails.getRequestPath()).thenReturn("AuditEvent/_search");

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("admin-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
		}
	}

	@Test
	void buildRuleList_auditEventPostSearch_auditRole_allowsAll() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.POST);
		when(myRequestDetails.getRequestPath()).thenReturn("AuditEvent/_search");

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("audit-api-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
		}
	}

	@Test
	void buildRuleList_auditEventGet_userRole_isUnauthorized() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.GET);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("user-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_auditEventGet_adminRole_auditRoleUnconfigured_allowsAll() {
		myAppProperties.getOauth().setAudit_role(null);
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.GET);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("admin-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
		}
	}

	@Test
	void buildRuleList_auditEventGet_adminRole_allowsAll() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.GET);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("admin-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
		}
	}

	@Test
	void buildRuleList_auditEventGet_auditRole_allowsAll() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.GET);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("audit-api-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
		}
	}

	@Test
	void buildRuleList_auditEventGet_auditRoleWithoutConfiguredAuditRole_isUnauthorized() {
		myAppProperties.getOauth().setAudit_role(null);
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.GET);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("audit-api-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_auditEventHistoryGet_userRole_isUnauthorized() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestPath()).thenReturn("AuditEvent/_history");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.GET);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("user-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_auditEventHistoryGet_adminRole_allowsAll() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestPath()).thenReturn("AuditEvent/_history");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.GET);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("admin-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
		}
	}

	@Test
	void buildRuleList_auditEventHistoryGet_auditRole_allowsAll() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestPath()).thenReturn("AuditEvent/_history");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.GET);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("audit-api-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
		}
	}

	@Test
	void buildRuleList_nonAuditEventResource_auditRoleOnly_isUnauthorized() {
		when(myRequestDetails.getResourceName()).thenReturn("Observation");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.GET);
		when(myRequestDetails.getRequestPath()).thenReturn("Observation");

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("audit-api-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_transaction_auditRole_allowsOnlyAuditEventCreates() {
		givenTransactionRequest();

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			givenVerifiedTokenWithRoles(helperMock, jwtMock, List.of("audit-api-role"));

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, auditEventTransactionRules());
		}
	}

	@Test
	void buildRuleList_transaction_auditRoleWithReadEntry_isUnauthorized() {
		assertAuditRoleTransactionIsUnauthorized(auditEventCreatePlus(Bundle.HTTPVerb.GET, "Patient/123", null));
	}

	@Test
	void buildRuleList_transaction_auditRoleWithOtherResourceCreate_isUnauthorized() {
		assertAuditRoleTransactionIsUnauthorized(auditEventCreatePlus(Bundle.HTTPVerb.POST, "Patient", new Patient()));
	}

	@Test
	void buildRuleList_transaction_auditRoleWithAuditEventUpdate_isUnauthorized() {
		assertAuditRoleTransactionIsUnauthorized(
			auditEventCreatePlus(Bundle.HTTPVerb.PUT, "AuditEvent/123", new AuditEvent()));
	}

	@Test
	void buildRuleList_transaction_auditRoleWithQueryInEntryUrl_isUnauthorized() {
		assertAuditRoleTransactionIsUnauthorized(
			auditEventCreatePlus(Bundle.HTTPVerb.POST, "AuditEvent?entity-name=x", new AuditEvent()));
	}

	@Test
	void buildRuleList_transaction_auditRoleWithEmptyBundle_isUnauthorized() {
		assertAuditRoleTransactionIsUnauthorized(new Bundle().setType(Bundle.BundleType.TRANSACTION));
	}

	@Test
	void buildRuleList_transaction_auditRoleUnconfigured_isUnauthorized() {
		myAppProperties.getOauth().setAudit_role(null);
		givenTransactionRequest();

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			givenVerifiedTokenWithRoles(helperMock, jwtMock, List.of("audit-api-role"));

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	// A transaction of AuditEvent creates is authorized with single AuditEvent creates, so it gets the
	// same roles as POST /AuditEvent and the AuditEvent-only rule list.
	@Test
	void buildRuleList_transaction_userRole_auditEventCreates_getAuditEventTransactionRules() {
		givenTransactionRequest();

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			givenVerifiedTokenWithRoles(helperMock, jwtMock, List.of("user-role"));

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, auditEventTransactionRules());
		}
	}

	@Test
	void buildRuleList_transaction_adminRole_auditEventCreates_getAuditEventTransactionRules() {
		givenTransactionRequest();

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			givenVerifiedTokenWithRoles(helperMock, jwtMock, List.of("admin-role"));

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, auditEventTransactionRules());
		}
	}

	@Test
	void buildRuleList_transaction_userRole_otherEntries_allowsAll() {
		givenTransactionRequest(auditEventCreatePlus(Bundle.HTTPVerb.POST, "Patient", new Patient()));

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			givenVerifiedTokenWithRoles(helperMock, jwtMock, List.of("user-role"));
			helperMock.when(() -> OAuth2Helper.getClaimAsString(myDecodedJwt, "patient")).thenReturn(null);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
		}
	}

	@Test
	void buildRuleList_transaction_unrelatedRole_isUnauthorized() {
		givenTransactionRequest();

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			givenVerifiedTokenWithRoles(helperMock, jwtMock, List.of("some-other-role"));

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_auditEventDelete_adminRole_isUnauthorized() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.DELETE);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("admin-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_auditEventDelete_auditRole_isUnauthorized() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.DELETE);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("audit-api-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_auditEventPatch_userRole_isUnauthorized() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.PATCH);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("user-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_auditEventPatch_adminRole_isUnauthorized() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.PATCH);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("admin-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_auditEventPut_userRole_isUnauthorized() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.PUT);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("user-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_auditEventPut_adminRole_isUnauthorized() {
		when(myRequestDetails.getResourceName()).thenReturn("AuditEvent");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.PUT);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("admin-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_subscriptionGet_userRole_isUnauthorized() {
		when(myRequestDetails.getResourceName()).thenReturn("Subscription");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.GET);
		when(myRequestDetails.getRequestPath()).thenReturn("Subscription/123");

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("user-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_subscriptionHistoryGet_userRole_isUnauthorized() {
		when(myRequestDetails.getResourceName()).thenReturn("Subscription");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.GET);
		when(myRequestDetails.getRequestPath()).thenReturn("Subscription/123/_history");

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("user-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_subscriptionPostSearch_userRole_isUnauthorized() {
		when(myRequestDetails.getResourceName()).thenReturn("Subscription");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.POST);
		when(myRequestDetails.getRequestPath()).thenReturn("Subscription/_search");

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("user-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	// A patient-context token must be refused too. Subscription has no Patient compartment search
	// parameter, so before this rule existed canBeInPatientCompartment sent it to allowAll - the
	// compartment restriction never applied to Subscription at all.
	@Test
	void buildRuleList_subscriptionGet_userRoleWithPatientClaim_isUnauthorized() {
		when(myRequestDetails.getResourceName()).thenReturn("Subscription");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.GET);
		when(myRequestDetails.getRequestPath()).thenReturn("Subscription/123");

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("user-role"));
			helperMock.when(() -> OAuth2Helper.getClaimAsString(myDecodedJwt, "patient")).thenReturn("456");
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
			helperMock.verify(() -> OAuth2Helper.canBeInPatientCompartment("Subscription"), times(0));
		}
	}

	@Test
	void buildRuleList_subscriptionGet_adminRole_allowsAll() {
		when(myRequestDetails.getResourceName()).thenReturn("Subscription");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.GET);
		when(myRequestDetails.getRequestPath()).thenReturn("Subscription/123");

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("admin-role"));
			helperMock.when(() -> OAuth2Helper.getClaimAsString(myDecodedJwt, "patient")).thenReturn(null);
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
		}
	}

	@Test
	void buildRuleList_subscriptionPut_userRole_isUnauthorized() {
		when(myRequestDetails.getResourceName()).thenReturn("Subscription");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.PUT);
		when(myRequestDetails.getRequestPath()).thenReturn("Subscription");

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("user-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	@Test
	void buildRuleList_subscriptionPost_userRole_isUnauthorized() {
		when(myRequestDetails.getResourceName()).thenReturn("Subscription");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.POST);
		when(myRequestDetails.getRequestPath()).thenReturn("Subscription");

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("user-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	// register-subscription.sh registers by conditional update, so an admin write must still go through.
	@Test
	void buildRuleList_subscriptionPut_adminRole_allowsAll() {
		when(myRequestDetails.getResourceName()).thenReturn("Subscription");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.PUT);
		when(myRequestDetails.getRequestPath()).thenReturn("Subscription");

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("admin-role"));
			helperMock.when(() -> OAuth2Helper.getClaimAsString(myDecodedJwt, "patient")).thenReturn(null);
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
		}
	}

	// An admin DELETE is how a registered Subscription is retired, so it has to stay allowed.
	@Test
	void buildRuleList_subscriptionDelete_adminRole_allowsAll() {
		when(myRequestDetails.getResourceName()).thenReturn("Subscription");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.DELETE);
		when(myRequestDetails.getRequestPath()).thenReturn("Subscription/123");

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("admin-role"));
			helperMock.when(() -> OAuth2Helper.getClaimAsString(myDecodedJwt, "patient")).thenReturn(null);
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
		}
	}

	@Test
	void buildRuleList_observationGet_userRoleWithoutPatientClaim_allowsAll() {
		when(myRequestDetails.getResourceName()).thenReturn("Observation");
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.GET);
		when(myRequestDetails.getRequestPath()).thenReturn("Observation/123");

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("user-role"));
			helperMock.when(() -> OAuth2Helper.getClaimAsString(myDecodedJwt, "patient")).thenReturn(null);
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
		}
	}

	@Test
	void buildRuleList_userRoleWithPatientClaim_buildsCompartmentRules() {
		when(myRequestDetails.getResourceName()).thenReturn("Observation");

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("user-role"));
			helperMock.when(() -> OAuth2Helper.getClaimAsString(myDecodedJwt, "patient")).thenReturn("456");
			helperMock.when(() -> OAuth2Helper.canBeInPatientCompartment("Observation")).thenReturn(true);
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, patientCompartmentRules("456"));
			helperMock.verify(() -> OAuth2Helper.canBeInPatientCompartment("Observation"), times(1));
		}
	}

	@Test
	void buildRuleList_userRoleWithPatientClaim_nonCompartmentResource_allowsAll() {
		when(myRequestDetails.getResourceName()).thenReturn("Binary");

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("user-role"));
			helperMock.when(() -> OAuth2Helper.getClaimAsString(myDecodedJwt, "patient")).thenReturn("456");
			helperMock.when(() -> OAuth2Helper.canBeInPatientCompartment("Binary")).thenReturn(false);
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
			helperMock.verify(() -> OAuth2Helper.canBeInPatientCompartment("Binary"), times(1));
		}
	}

	@Test
	void buildRuleList_tokenVerificationCheckedFailure_throwsAuthenticationException() {
		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString()))
				.thenThrow(new NoSuchAlgorithmException("unsupported"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			assertThrows(AuthenticationException.class, () -> myInterceptor.buildRuleList(myRequestDetails));
		}
	}

	@Test
	void buildRuleList_tokenVerificationFailure_throwsAuthenticationException() {
		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString()))
				.thenThrow(new RuntimeException("bad signature"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			assertThrows(AuthenticationException.class, () -> myInterceptor.buildRuleList(myRequestDetails));
		}
	}

	@Test
	void buildRuleList_verifiedToken_storesActingIdentity() {
		Map<Object, Object> userData = new HashMap<>();
		when(myRequestDetails.getUserData()).thenReturn(userData);
		when(myRequestDetails.getHeader(ActingIdentityResolver.HEADER)).thenReturn("none");
		myAppProperties.getOauth().setIdentity_header_clients(List.of("omnibus-api"));

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class);
			 MockedStatic<ActingIdentityResolver> resolverMock = mockStatic(ActingIdentityResolver.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("admin-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);
			resolverMock.when(() -> ActingIdentityResolver.resolve(myDecodedJwt, "none", List.of("omnibus-api")))
				.thenReturn(ActingIdentity.NO_PERSON);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
			assertEquals(ActingIdentity.NO_PERSON, userData.get(ActingIdentity.USER_DATA_KEY));

			myInterceptor.buildRuleList(myRequestDetails);
			resolverMock.verify(() -> ActingIdentityResolver.resolve(any(), any(), any()), times(1));
		}
	}

	@Test
	void buildRuleList_resolverFailure_storesLostAndKeepsTheRules() {
		Map<Object, Object> userData = new HashMap<>();
		when(myRequestDetails.getUserData()).thenReturn(userData);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class);
			 MockedStatic<ActingIdentityResolver> resolverMock = mockStatic(ActingIdentityResolver.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("admin-role"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);
			resolverMock.when(() -> ActingIdentityResolver.resolve(any(), any(), any()))
				.thenThrow(new IllegalStateException("boom"));

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, allowAllRules());
			assertEquals(ActingIdentity.LOST, userData.get(ActingIdentity.USER_DATA_KEY));
		}
	}

	@Test
	void buildRuleList_verifiedToken_storesTheCallingClient() {
		Map<Object, Object> userData = new HashMap<>();
		when(myRequestDetails.getUserData()).thenReturn(userData);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
			helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(List.of("admin-role"));
			helperMock.when(() -> OAuth2Helper.getClaimAsString(myDecodedJwt, "azp")).thenReturn("analytics-workers");
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			myInterceptor.buildRuleList(myRequestDetails);

			assertEquals("analytics-workers", CallingClient.from(myRequestDetails));
		}
	}

	@Test
	void buildRuleList_tokenVerificationFailure_storesNoActingIdentity() {
		Map<Object, Object> userData = new HashMap<>();
		when(myRequestDetails.getUserData()).thenReturn(userData);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
			helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
			helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString()))
				.thenThrow(new GeneralSecurityException("wrong issuer"));
			jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);

			assertThrows(AuthenticationException.class, () -> myInterceptor.buildRuleList(myRequestDetails));
			assertFalse(userData.containsKey(ActingIdentity.USER_DATA_KEY));
			assertFalse(userData.containsKey(CallingClient.USER_DATA_KEY));
		}
	}

	@Test
	void buildRuleList_patientRead_auditRole_allowsPatientReadOnly() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.READ, "Patient/123", Map.of());
		assertRolesGetRules(List.of("audit-api-role"), auditPatientReadRules());
	}

	@Test
	void buildRuleList_patientSearchById_auditRole_allowsPatientReadOnly() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient",
			Map.of("_id", new String[] {"123,456"}, "_elements", new String[] {"identifier"}, "_count", new String[] {"2"}));
		assertRolesGetRules(List.of("audit-api-role"), auditPatientReadRules());
	}

	@Test
	void buildRuleList_patientSearchByIdentifier_auditRole_allowsPatientReadOnly() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient",
			Map.of("identifier", new String[] {"urn:ehr|abc"}, "_elements", new String[] {"identifier"}));
		assertRolesGetRules(List.of("audit-api-role"), auditPatientReadRules());
	}

	@Test
	void buildRuleList_patientPostSearch_auditRole_allowsPatientReadOnly() {
		givenPatientRequest(RequestTypeEnum.POST, RestOperationTypeEnum.SEARCH_TYPE, "Patient/_search",
			Map.of("identifier", new String[] {"urn:ehr|abc"}, "_format", new String[] {"json"}));
		assertRolesGetRules(List.of("audit-api-role"), auditPatientReadRules());
	}

	@Test
	void buildRuleList_patientSearchWithHas_auditRole_isUnauthorized() {
		assertAuditRolePatientSearchIsUnauthorized("_has:Observation:patient:code");
	}

	@Test
	void buildRuleList_patientSearchWithChain_auditRole_isUnauthorized() {
		assertAuditRolePatientSearchIsUnauthorized("general-practitioner.name");
	}

	@Test
	void buildRuleList_patientSearchWithRevinclude_auditRole_isUnauthorized() {
		assertAuditRolePatientSearchIsUnauthorized("_revinclude");
	}

	@Test
	void buildRuleList_patientSearchWithInclude_auditRole_isUnauthorized() {
		assertAuditRolePatientSearchIsUnauthorized("_include");
	}

	@Test
	void buildRuleList_patientSearchWithModifier_auditRole_isUnauthorized() {
		assertAuditRolePatientSearchIsUnauthorized("identifier:missing");
	}

	@Test
	void buildRuleList_patientHistory_auditRole_isUnauthorized() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.HISTORY_INSTANCE, "Patient/123/_history", Map.of());
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	@Test
	void buildRuleList_patientVread_auditRole_isUnauthorized() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.VREAD, "Patient/123/_history/1", Map.of());
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	@Test
	void buildRuleList_patientEverything_auditRole_isUnauthorized() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.EXTENDED_OPERATION_INSTANCE, "Patient/123/$everything", Map.of());
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	@Test
	void buildRuleList_patientCreate_auditRole_isUnauthorized() {
		givenPatientRequest(RequestTypeEnum.POST, RestOperationTypeEnum.CREATE, "Patient", Map.of());
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	@Test
	void buildRuleList_patientUpdate_auditRole_isUnauthorized() {
		givenPatientRequest(RequestTypeEnum.PUT, RestOperationTypeEnum.UPDATE, "Patient/123", Map.of());
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	@Test
	void buildRuleList_patientPatch_auditRole_isUnauthorized() {
		givenPatientRequest(RequestTypeEnum.PATCH, RestOperationTypeEnum.PATCH, "Patient/123", Map.of());
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	@Test
	void buildRuleList_patientDelete_auditRole_isUnauthorized() {
		givenPatientRequest(RequestTypeEnum.DELETE, RestOperationTypeEnum.DELETE, "Patient/123", Map.of());
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	@Test
	void buildRuleList_patientSearch_auditRoleUnconfigured_isUnauthorized() {
		myAppProperties.getOauth().setAudit_role(null);
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient",
			Map.of("_id", new String[] {"123"}));
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	@Test
	void buildRuleList_transaction_auditRoleWithOnlyPatientRead_isUnauthorized() {
		Bundle bundle = new Bundle().setType(Bundle.BundleType.TRANSACTION);
		addEntry(bundle, Bundle.HTTPVerb.GET, "Patient/123", null);
		assertAuditRoleTransactionIsUnauthorized(bundle);
	}

	@Test
	void buildRuleList_patientSearchWithHas_auditAndUserRoles_allowsAll() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient",
			Map.of("_has:Observation:patient:code", new String[] {"1234-5"}));
		assertRolesGetRules(List.of("audit-api-role", "user-role"), allowAllRules());
	}

	@Test
	void buildRuleList_patientSearchWithoutFilter_auditRole_isUnauthorized() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient",
			Map.of("_count", new String[] {"200"}, "_elements", new String[] {"identifier"}));
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	@Test
	void buildRuleList_patientSearchWithNoParameters_auditRole_isUnauthorized() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient", Map.of());
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	@Test
	void buildRuleList_patientSearchWithBlankId_auditRole_isUnauthorized() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient",
			Map.of("_id", new String[] {""}));
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	@Test
	void buildRuleList_patientSearchWithSeparatorOnlyId_auditRole_isUnauthorized() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient",
			Map.of("_id", new String[] {" , "}));
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	@Test
	void buildRuleList_patientSearchWithSeparatorOnlyIdentifier_auditRole_isUnauthorized() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient",
			Map.of("identifier", new String[] {"|"}));
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	@Test
	void buildRuleList_patientSearchWithSystemOnlyIdentifier_auditRole_isUnauthorized() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient",
			Map.of("identifier", new String[] {"https://elimu.io/systems/patients|"}));
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	@Test
	void buildRuleList_patientSearchWithOneSystemOnlyIdentifierToken_auditRole_isUnauthorized() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient",
			Map.of("identifier", new String[] {"urn:ehr|abc,urn:ehr|"}));
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	@Test
	void buildRuleList_patientSearchWithOneEmptyIdToken_auditRole_isUnauthorized() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient",
			Map.of("_id", new String[] {"123,"}));
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	@Test
	void buildRuleList_patientSearchByIdentifierWithEmptySystem_auditRole_allowsPatientReadOnly() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient",
			Map.of("identifier", new String[] {"|abc"}));
		assertRolesGetRules(List.of("audit-api-role"), auditPatientReadRules());
	}

	@Test
	void buildRuleList_patientSearchByIdentifierWithEscapedComma_auditRole_allowsPatientReadOnly() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient",
			Map.of("identifier", new String[] {"urn:ehr|a\\,b"}));
		assertRolesGetRules(List.of("audit-api-role"), auditPatientReadRules());
	}

	@Test
	void buildRuleList_patientSearchWithSystemOnlyIdentifierAndedWithFullOne_auditRole_allowsPatientReadOnly() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient",
			Map.of("identifier", new String[] {"urn:ehr|", "urn:ehr|abc"}));
		assertRolesGetRules(List.of("audit-api-role"), auditPatientReadRules());
	}

	@Test
	void buildRuleList_patientSearchByIdentifierValueOnly_auditRole_allowsPatientReadOnly() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient",
			Map.of("identifier", new String[] {"abc"}));
		assertRolesGetRules(List.of("audit-api-role"), auditPatientReadRules());
	}

	@Test
	void buildRuleList_patientRead_auditRoleWithPatientClaim_isUnauthorized() {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.READ, "Patient/123", Map.of());

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			givenVerifiedTokenWithRoles(helperMock, jwtMock, List.of("audit-api-role"));
			helperMock.when(() -> OAuth2Helper.getClaimAsString(myDecodedJwt, "patient")).thenReturn("456");

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	private void givenPatientRequest(RequestTypeEnum requestType, RestOperationTypeEnum operation, String path,
			Map<String, String[]> parameters) {
		when(myRequestDetails.getResourceName()).thenReturn("Patient");
		when(myRequestDetails.getRequestType()).thenReturn(requestType);
		when(myRequestDetails.getRequestPath()).thenReturn(path);
		when(myRequestDetails.getRestOperationType()).thenReturn(operation);
		when(myRequestDetails.getParameters()).thenReturn(parameters);
	}

	private void assertAuditRolePatientSearchIsUnauthorized(String parameter) {
		givenPatientRequest(RequestTypeEnum.GET, RestOperationTypeEnum.SEARCH_TYPE, "Patient",
			Map.of("_id", new String[] {"123"}, parameter, new String[] {"x"}));
		assertRolesGetRules(List.of("audit-api-role"), unauthorizedRules());
	}

	private void assertRolesGetRules(List<String> roles, List<IAuthRule> expected) {
		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			givenVerifiedTokenWithRoles(helperMock, jwtMock, roles);

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, expected);
		}
	}

	private List<IAuthRule> auditPatientReadRules() {
		return new RuleBuilder()
			.allow().read().resourcesOfType("Patient").withAnyId().andThen()
			.denyAll()
			.build();
	}

	private void givenTransactionRequest() {
		Bundle bundle = new Bundle().setType(Bundle.BundleType.TRANSACTION);
		addEntry(bundle, Bundle.HTTPVerb.POST, "AuditEvent", new AuditEvent());
		addEntry(bundle, Bundle.HTTPVerb.POST, "AuditEvent", new AuditEvent());
		givenTransactionRequest(bundle);
	}

	private void givenTransactionRequest(Bundle bundle) {
		when(myRequestDetails.getResourceName()).thenReturn(null);
		when(myRequestDetails.getRequestType()).thenReturn(RequestTypeEnum.POST);
		when(myRequestDetails.getRequestPath()).thenReturn("");
		when(myRequestDetails.getRestOperationType()).thenReturn(RestOperationTypeEnum.TRANSACTION);
		when(myRequestDetails.getResource()).thenReturn(bundle);
	}

	private static Bundle auditEventCreatePlus(Bundle.HTTPVerb method, String url, Resource resource) {
		Bundle bundle = new Bundle().setType(Bundle.BundleType.TRANSACTION);
		addEntry(bundle, Bundle.HTTPVerb.POST, "AuditEvent", new AuditEvent());
		addEntry(bundle, method, url, resource);
		return bundle;
	}

	private static void addEntry(Bundle bundle, Bundle.HTTPVerb method, String url, Resource resource) {
		bundle.addEntry().setResource(resource).getRequest().setMethod(method).setUrl(url);
	}

	private void assertAuditRoleTransactionIsUnauthorized(Bundle bundle) {
		givenTransactionRequest(bundle);

		try (MockedStatic<OAuth2Helper> helperMock = mockStatic(OAuth2Helper.class);
			 MockedStatic<JWT> jwtMock = mockStatic(JWT.class)) {
			givenVerifiedTokenWithRoles(helperMock, jwtMock, List.of("audit-api-role"));

			List<IAuthRule> rules = myInterceptor.buildRuleList(myRequestDetails);
			assertRuleListMatches(rules, unauthorizedRules());
		}
	}

	private void givenVerifiedTokenWithRoles(MockedStatic<OAuth2Helper> helperMock, MockedStatic<JWT> jwtMock,
			List<String> roles) {
		helperMock.when(() -> OAuth2Helper.hasToken(myRequestDetails)).thenReturn(true);
		helperMock.when(() -> OAuth2Helper.getToken(myRequestDetails)).thenReturn(TEST_TOKEN);
		helperMock.when(() -> OAuth2Helper.verify(any(DecodedJWT.class), anyString(), anyString())).thenAnswer(invocation -> null);
		helperMock.when(() -> OAuth2Helper.getClientRoles(myDecodedJwt, "client-a")).thenReturn(roles);
		jwtMock.when(() -> JWT.decode(TEST_TOKEN)).thenReturn(myDecodedJwt);
	}

	private List<IAuthRule> auditEventTransactionRules() {
		return new RuleBuilder()
			.allow().transaction().withAnyOperation().andApplyNormalRules().andThen()
			.allow().create().resourcesOfType("AuditEvent").withAnyId().andThen()
			.allow().read().resourcesOfType("AuditEvent").withAnyId().andThen()
			.denyAll()
			.build();
	}

	private void assertRuleListMatches(List<IAuthRule> actual, List<IAuthRule> expected) {
		assertEquals(expected.size(), actual.size(), "Rule count mismatch");
		for (int i = 0; i < expected.size(); i++) {
			assertEquals(expected.get(i).toString(), actual.get(i).toString(), "Rule mismatch at index " + i);
		}
	}

	private List<IAuthRule> allowAllRules() {
		return new RuleBuilder()
			.allowAll()
			.build();
	}

	private List<IAuthRule> unauthorizedRules() {
		return new RuleBuilder()
			.allow().metadata().andThen()
			.denyAll()
			.build();
	}

	private List<IAuthRule> patientCompartmentRules(String patientId) {
		IdType patientIdType = new IdType("Patient", patientId);
		return new RuleBuilder()
			.allow().read().allResources().inCompartment("Patient", patientIdType).andThen()
			.allow().patch().allRequests().andThen()
			.allow().write().allResources().inCompartment("Patient", patientIdType).andThen()
			.allow().delete().allResources().inCompartment("Patient", patientIdType).andThen()
			.allow().transaction().withAnyOperation().andApplyNormalRules().andThen()
			.denyAll()
			.build();
	}
}
