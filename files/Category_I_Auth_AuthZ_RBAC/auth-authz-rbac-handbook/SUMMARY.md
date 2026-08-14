# Summary

* [Introduction](README.md)
* [Architecture & Concept Map](ARCHITECTURE.md)
* [Style Guide](BOOK_STYLE_GUIDE.md)

## Part I — Foundations

* [1. Understanding Authentication and Authorization Systems](part-1-foundations/01-understanding-authentication-and-authorization-systems/README.md)
* [2. Identity vs Authentication vs Authorization](part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md)
* [3. Authentication Models](part-1-foundations/03-authentication-models/README.md)
* [4. Authorization Models](part-1-foundations/04-authorization-models/README.md)
* [5. Privilege and Least Privilege](part-1-foundations/05-privilege-and-least-privilege/README.md)
* [6. Sessions vs Tokens](part-1-foundations/06-sessions-vs-tokens/README.md)
* [7. Trust Boundaries](part-1-foundations/07-trust-boundaries/README.md)
* [8. Threat Model for AuthN and AuthZ](part-1-foundations/08-threat-model-for-authn-and-authz/README.md)
* [9. Glossary and Decision Framework](part-1-foundations/09-glossary-and-decision-framework/README.md)

## Part II — Core Domain Model

* [1. Entities, Aggregates, Relationships](part-2-domain-model/01-entities-aggregates-relationships/README.md)
* [2. Principal](part-2-domain-model/02-principal/README.md)
* [3. Credential](part-2-domain-model/03-credential/README.md)
* [4. Role](part-2-domain-model/04-role/README.md)
* [5. Permission](part-2-domain-model/05-permission/README.md)
* [6. Policy](part-2-domain-model/06-policy/README.md)
* [7. Session](part-2-domain-model/07-session/README.md)
* [8. Token](part-2-domain-model/08-token/README.md)
* [9. Scope and Claim](part-2-domain-model/09-scope-and-claim/README.md)
* [10. Grant and Delegation](part-2-domain-model/10-grant-and-delegation/README.md)
* [11. Audit Log](part-2-domain-model/11-audit-log/README.md)
* [12. Domain Model Consolidated](part-2-domain-model/12-domain-model-consolidated/README.md)

## Part III — Architecture

* [1. Layered AuthN/AuthZ Architecture](part-3-architecture/01-layered-authn-authz-architecture/README.md)
* [2. UI-to-Service Auth Architecture](part-3-architecture/02-ui-to-service-auth-architecture/README.md)
* [3. Service-to-Service Auth Architecture](part-3-architecture/03-service-to-service-auth-architecture/README.md)
* [4. Service-to-External-Service Auth Architecture](part-3-architecture/04-service-to-external-service-auth-architecture/README.md)
* [5. API Gateway and BFF Patterns](part-3-architecture/05-api-gateway-and-bff-patterns/README.md)
* [6. SSO and Federation](part-3-architecture/06-sso-and-federation/README.md)
* [7. OAuth2/OIDC Flows Deep Dive](part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md)
* [8. Session vs Token Architecture](part-3-architecture/08-session-vs-token-architecture/README.md)
* [9. Authorization Middleware and Enforcement Points](part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)
* [10. Scaling AuthN/AuthZ Services](part-3-architecture/10-scaling-authn-authz-services/README.md)

## Part IV — Distributed Systems

* [1. Token Propagation Across Services](part-4-distributed-systems/01-token-propagation-across-services/README.md)
* [2. mTLS and Service Identity](part-4-distributed-systems/02-mtls-and-service-identity/README.md)
* [3. Zero Trust Architecture](part-4-distributed-systems/03-zero-trust-architecture/README.md)
* [4. Key Management and Rotation](part-4-distributed-systems/04-key-management-and-rotation/README.md)
* [5. Revocation and Logout Everywhere](part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
* [6. Distributed Authorization Caching](part-4-distributed-systems/06-distributed-authorization-caching/README.md)
* [7. Multi-Tenant Isolation](part-4-distributed-systems/07-multi-tenant-isolation/README.md)
* [8. Clock Skew and Token Expiry](part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md)
* [9. Consistency of Permission Changes](part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
* [10. Failure Modes and Fallback](part-4-distributed-systems/10-failure-modes-and-fallback/README.md)

## Part V — Design Patterns

* [1. RBAC Engine Pattern](part-5-design-patterns/01-rbac-engine-pattern/README.md)
* [2. PEP/PDP/PIP/PAP Pattern](part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md)
* [3. Strategy Pattern for AuthN Providers](part-5-design-patterns/03-strategy-pattern-for-authn-providers/README.md)
* [4. Chain of Responsibility for Middleware](part-5-design-patterns/04-chain-of-responsibility-for-middleware/README.md)
* [5. Decorator for Permission Checks](part-5-design-patterns/05-decorator-for-permission-checks/README.md)
* [6. Delegation and Impersonation Pattern](part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md)
* [7. Adapter Pattern for External IdPs](part-5-design-patterns/07-adapter-pattern-for-external-idps/README.md)
* [8. Specification Pattern for Policy Rules](part-5-design-patterns/08-specification-pattern-for-policy-rules/README.md)
* [9. Proxy Pattern for Gateways](part-5-design-patterns/09-proxy-pattern-for-gateways/README.md)
* [10. Observer Pattern for Audit Events](part-5-design-patterns/10-observer-pattern-for-audit-events/README.md)

## Part VI — Case Studies

* [1. Web App Login and Session](part-6-case-studies/01-web-app-login-and-session/README.md)
* [2. Mobile App OAuth2/OIDC](part-6-case-studies/02-mobile-app-oauth2-oidc/README.md)
* [3. Microservices mTLS + JWT Mesh](part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md)
* [4. Third-Party API Integration](part-6-case-studies/04-third-party-api-integration/README.md)
* [5. Admin RBAC Console](part-6-case-studies/05-admin-rbac-console/README.md)
* [6. Multi-Tenant SaaS Authorization](part-6-case-studies/06-multi-tenant-saas-authorization/README.md)
* [7. CI/CD Pipeline Service Accounts](part-6-case-studies/07-cicd-pipeline-service-accounts/README.md)
* [8. SSO Portal for Enterprise](part-6-case-studies/08-sso-portal-for-enterprise/README.md)
* [9. Public API Platform with API Keys](part-6-case-studies/09-public-api-platform-with-api-keys/README.md)
* [10. Bank-Grade MFA and Step-Up Auth](part-6-case-studies/10-bank-grade-mfa-and-step-up-auth/README.md)
* [11. IoT Device Identity and Provisioning](part-6-case-studies/11-iot-device-identity-and-provisioning/README.md)
* [12. Generic Authorization Engine](part-6-case-studies/12-generic-authorization-engine/README.md)

## Part VII — Interview Guide

* [1. Decision Tree](part-7-interview-guide/01-decision-tree/README.md)
* [2. Common Mistakes](part-7-interview-guide/02-common-mistakes/README.md)
* [3. Follow-up Questions](part-7-interview-guide/03-follow-up-questions/README.md)
* [4. Optimization and Tradeoffs](part-7-interview-guide/04-optimization-and-tradeoffs/README.md)
* [5. Interview Checklist](part-7-interview-guide/05-interview-checklist/README.md)
* [6. How to Think in the Interview](part-7-interview-guide/06-how-to-think-in-the-interview/README.md)

## Appendix

* [Glossary](appendix/glossary.md)
* [Design Checklist](appendix/design-checklist.md)
* [Security Checklist](appendix/security-checklist.md)
* [API Checklist](appendix/api-checklist.md)
* [Consistency and Concurrency Checklist](appendix/consistency-checklist.md)
* [Decision Trees](appendix/decision-trees.md)
