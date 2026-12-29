package ca.uhn.fhir.jpa.starter.audit.balp;

import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

import ca.uhn.fhir.context.ConfigurationException;
import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.context.FhirVersionEnum;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.dao.tx.IHapiTransactionService;
import ca.uhn.fhir.jpa.search.cache.ISearchCacheSvc;
import ca.uhn.fhir.jpa.starter.AppProperties;

/**
 * The BALP beans, built only when {@code hapi.fhir.audit.enabled} is true.
 *
 * <p>The application's component scan finds this class, and the starter registers
 * {@link BalpCaptureInterceptor} through {@code hapi.fhir.custom-interceptor-classes}, so no upstream
 * file refers to BALP.
 *
 * <p>A server with the flag on that cannot record events refuses to start rather than run unaudited:
 * HAPI builds BALP events as R4 resources, the sink places each event by the request's tenant and a
 * request in patient-id partitioning mode has none, every event names the server that answered, and an
 * interceptor that is not listed is never registered.
 */
@Configuration
@Conditional(BalpAuditConfigCondition.class)
@EnableConfigurationProperties(BalpAuditProperties.class)
public class BalpAuditConfig {

	@Bean
	public BalpAuditContextServices balpAuditContextServices() {
		return new BalpAuditContextServices();
	}

	@Bean
	public BalpAuditEventSink balpAuditEventSink(
			BalpAuditProperties theProperties,
			DaoRegistry theDaoRegistry,
			IHapiTransactionService theTransactionService,
			ISearchCacheSvc theSearchCacheSvc) {
		String serverIdentity = StringUtils.trimToNull(theProperties.getServer_identity());
		if (serverIdentity == null) {
			throw new ConfigurationException("BALP audit is enabled but hapi.fhir.audit.server_identity is not set");
		}
		return new BalpAuditEventSink(theDaoRegistry, theTransactionService, theSearchCacheSvc, serverIdentity);
	}

	@Bean
	public BalpCaptureInterceptor balpCaptureInterceptor(
			FhirContext theFhirContext,
			AppProperties theAppProperties,
			BalpAuditEventSink theSink,
			BalpAuditContextServices theContextServices) {
		FhirVersionEnum version = theFhirContext.getVersion().getVersion();
		if (version != FhirVersionEnum.R4) {
			throw new ConfigurationException("BALP audit supports only R4, and this server is " + version);
		}
		AppProperties.Partitioning partitioning = theAppProperties.getPartitioning();
		if (partitioning != null && Boolean.TRUE.equals(partitioning.getPatient_id_partitioning_mode())) {
			throw new ConfigurationException("BALP audit does not support patient-id partitioning mode");
		}
		List<String> interceptors = theAppProperties.getCustomInterceptorClasses();
		if (interceptors == null || !interceptors.contains(BalpCaptureInterceptor.class.getName())) {
			throw new ConfigurationException("BALP audit is enabled but hapi.fhir.custom-interceptor-classes does not list "
					+ BalpCaptureInterceptor.class.getName());
		}
		return new BalpCaptureInterceptor(theSink, theContextServices);
	}
}
