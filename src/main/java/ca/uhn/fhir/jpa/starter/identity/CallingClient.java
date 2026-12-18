package ca.uhn.fhir.jpa.starter.identity;

import org.apache.commons.lang3.StringUtils;

import ca.uhn.fhir.rest.api.server.RequestDetails;

/**
 * The Keycloak client that called the server, from the verified token's {@code azp} claim. A shared
 * client such as {@code omnibus-api} names itself here, not the service that used it.
 */
public final class CallingClient {

	public static final String USER_DATA_KEY = CallingClient.class.getName();

	private CallingClient() {}

	/** Records the client on the request. A blank value records nothing. */
	public static void store(RequestDetails theRequest, String theAzp) {
		if (theRequest != null && StringUtils.isNotBlank(theAzp)) {
			theRequest.getUserData().put(USER_DATA_KEY, theAzp.trim());
		}
	}

	/** Returns the client recorded on the request, or null when none was. */
	public static String from(RequestDetails theRequest) {
		Object client = theRequest == null ? null : theRequest.getUserData().get(USER_DATA_KEY);
		return client instanceof String value ? value : null;
	}
}
