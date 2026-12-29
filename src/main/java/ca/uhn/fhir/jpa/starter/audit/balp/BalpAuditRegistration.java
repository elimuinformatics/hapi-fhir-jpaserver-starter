package ca.uhn.fhir.jpa.starter.audit.balp;

import java.util.function.Supplier;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import ca.uhn.fhir.context.FhirVersionEnum;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.dao.tx.IHapiTransactionService;
import ca.uhn.fhir.jpa.search.cache.ISearchCacheSvc;
import ca.uhn.fhir.jpa.starter.AppProperties;
import ca.uhn.fhir.rest.server.RestfulServer;
import ca.uhn.fhir.storage.interceptor.balp.BalpAuditCaptureInterceptor;

public final class BalpAuditRegistration {

	private static final Logger ourLog = LoggerFactory.getLogger(BalpAuditRegistration.class);

	private BalpAuditRegistration() {}

	/**
	 * Registers BALP capture when {@code hapi.fhir.audit.enabled} is true.
	 *
	 * <p>The capture interceptor is registered on the server, not on the global interceptor service: its
	 * hooks expect a servlet request, and the sink's own writes, which use a system request, then never
	 * reach it.
	 *
	 * <p>Capture is refused on a server that is not R4, because HAPI builds BALP events as R4 resources,
	 * and in patient-id partitioning mode, because the sink places each event by the request's tenant
	 * and a request in that mode has none. It is also refused when {@code hapi.fhir.audit.server_identity}
	 * is unset, because every event names the server that answered.
	 *
	 * @return whether the interceptor was registered
	 */
	public static boolean registerIfEnabled(
			RestfulServer theServer,
			AppProperties theAppProperties,
			DaoRegistry theDaoRegistry,
			Supplier<IHapiTransactionService> theTransactionService,
			Supplier<ISearchCacheSvc> theSearchCacheSvc) {
		if (!Boolean.TRUE.equals(theAppProperties.getAudit().getEnabled())) {
			return false;
		}
		FhirVersionEnum version = theServer.getFhirContext().getVersion().getVersion();
		if (version != FhirVersionEnum.R4) {
			ourLog.error("BALP capture is not registered: it supports only R4, and this server is {}", version);
			return false;
		}
		AppProperties.Partitioning partitioning = theAppProperties.getPartitioning();
		if (partitioning != null && Boolean.TRUE.equals(partitioning.getPatient_id_partitioning_mode())) {
			ourLog.error("BALP capture is not registered: it does not support patient-id partitioning mode");
			return false;
		}
		String serverIdentity = StringUtils.trimToNull(theAppProperties.getAudit().getServer_identity());
		if (serverIdentity == null) {
			ourLog.error("BALP capture is not registered: hapi.fhir.audit.server_identity is not set");
			return false;
		}
		BalpAuditEventSink sink = new BalpAuditEventSink(
				theDaoRegistry, theTransactionService.get(), theSearchCacheSvc.get(), serverIdentity);
		theServer.registerInterceptor(new BalpAuditCaptureInterceptor(sink, new BalpAuditContextServices()));
		return true;
	}
}
