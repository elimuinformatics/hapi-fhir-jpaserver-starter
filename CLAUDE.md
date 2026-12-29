# hapi-fhir-jpaserver-starter (Elimu fork)

This repo is our fork of [hapifhir/hapi-fhir-jpaserver-starter](https://github.com/hapifhir/hapi-fhir-jpaserver-starter).
The basic rule: **don't make it harder to take updates from upstream.** Every rule below follows from it.

## Upstream files

Prefer HAPI's own way of doing something, without changing upstream files. This is a preference,
not a ban: when an edit to an upstream file is unavoidable, keep it minimal. Leave the fork's
existing edits to upstream files alone.

- Fork documentation goes in `docs/`, not `README.md`.
- Defaults go in code, not `src/main/resources/application.yaml`. Tests set their own properties,
  and deployments such as `hapi-fhir-r4` bring their own `application.yaml`.

## New code

Register new interceptors and providers through configuration whenever possible. The starter
already registers classes listed in `hapi.fhir.custom-interceptor-classes` and
`hapi.fhir.custom-provider-classes` (see `registerCustomInterceptors` and `registerCustomProviders`
in `src/main/java/ca/uhn/fhir/jpa/starter/common/StarterJpaConfig.java`).

## Bug fixes

If upstream already has the fix, strongly prefer updating our fork from upstream over patching it here.

## Upstream updates

Follow the runbook [How to upgrade our hapi-fhir-jpaserver-starter fork](https://meliorix.atlassian.net/wiki/spaces/ENG/pages/1988231170/How+to+upgrade+our+hapi-fhir-jpaserver-starter+fork).
Updates are difficult and need data migrations, so not everyone should attempt one. Claude must
not start an upstream update itself; raise it with the team instead.

## Naming

- Class names don't carry an `Elimu` prefix.
- Settings are named for what they turn on, not for the HAPI mechanism behind them:
  `hapi.fhir.audit.enabled`, not `hapi.fhir.balp.enabled`.
