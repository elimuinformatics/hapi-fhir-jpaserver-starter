package ca.uhn.fhir.jpa.starter.audit.balp;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code hapi.fhir.audit}: record an AuditEvent for each RESTful data access, currently through IHE
 * Basic Audit Log Patterns (BALP).
 *
 * <p>Bound here rather than in {@code AppProperties}, which binds {@code hapi.fhir} and ignores fields it
 * does not know, so the setting adds nothing to that upstream file.
 */
@ConfigurationProperties(prefix = "hapi.fhir.audit")
public class BalpAuditProperties {

	private boolean enabled = false;

	/** This server's identity under https://elimu.io/systems/services, such as hapi-fhir-r4-baystate. */
	private String server_identity;

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public String getServer_identity() {
		return server_identity;
	}

	public void setServer_identity(String server_identity) {
		this.server_identity = server_identity;
	}
}
