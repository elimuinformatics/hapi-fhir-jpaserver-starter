package ca.uhn.fhir.jpa.starter.audit.balp;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** Creates the BALP beans only when {@code hapi.fhir.audit.enabled} is true. */
public class BalpAuditConfigCondition implements Condition {

	@Override
	public boolean matches(ConditionContext theConditionContext, AnnotatedTypeMetadata theAnnotatedTypeMetadata) {
		return Boolean.parseBoolean(theConditionContext.getEnvironment().getProperty("hapi.fhir.audit.enabled"));
	}
}
