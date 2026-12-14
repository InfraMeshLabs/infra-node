# Security Policy

This policy covers **InfraMesh Node SDK (`io.github.inframeshai:inframesh-node`)**. Security policy is shared across the InfraMesh repositories
(infra-console, infra-node, infra-router, infra-worker, infra-deploy); only the supported versions and the scope differ.

## Supported Versions

InfraMesh is in pre-1.0 development. Security fixes are made only in the **latest released version**;
we do not backport fixes to older 0.x releases. Versions that have not been released - including the
version under development on the `dev` branch - are not supported releases.

| Version | Supported |
| --- | --- |
| Latest version published on Maven Central (0.1.x) | Yes |
| Older 0.1.x versions | No - upgrade to the latest published version |
| Unpublished versions (for example the next 0.1.x under development) | No - not a release |

The compatibility and deprecation policy for 1.x is drafted in the README
([Compatibility policy](README.md#compatibility-policy-for-1x---release-candidate-draft-not-frozen-yet)) and becomes binding
when the 1.0 contract is frozen and 1.0.0 is released. 1.x is not released yet, so it is not listed above.
No 1.x support period or end-of-life date has been set yet.

## Scope

- The SDK's public API and its auto-configured behaviour (API key filter, public paths, capability declaration).
- The InfraMesh wire protocol ([docs/wire-protocol.md](docs/wire-protocol.md)): DIRECT HTTP paths and OUTBOUND WebSocket messages.
- DIRECT and OUTBOUND connections: node API key checks, OUTBOUND registration, handshake and credentials, message handling and limits.
- Authentication and capability contracts between the Console and nodes.
- Artifact integrity: published Maven Central artifacts, their signatures and the release workflow.

Out of scope: vulnerabilities in third-party AI runtimes and services (for example Ollama, vLLM,
OpenAI-compatible providers, Laya), in your own reverse proxy, database or Redis, and deployments that
deviate from the documented security settings (for example exposing plain HTTP to untrusted networks).
Report those to their own projects.

## Reporting a Vulnerability

Please do **not** report security vulnerabilities through public GitHub issues, discussions or pull requests.

The reporting channel for InfraMesh is **GitHub Private Vulnerability Reporting**. There is no separate security email address.

1. Open the repository's **Security** tab and choose **Report a vulnerability**
   (direct link: <https://github.com/InfraMeshLabs/infra-node/security/advisories/new>).
2. Describe the issue as below. The report stays private between you and the maintainers.

Private vulnerability reporting has to be enabled by the maintainers for each repository. If the
**Report a vulnerability** button is not shown, it is not enabled for this repository yet. In that case
open a public issue titled `Security contact request` that contains **no** details of the problem
(no description, affected component, logs or proof of concept), and wait until a private channel is offered.

## Information to Include

- The affected repository, component and version (release, image tag or commit).
- What is affected and who can trigger it (for example an unauthenticated client, a team member, a node, a Worker).
- Steps or conditions to reproduce it.
- The security impact you expect (for example authentication bypass, data reaching an external provider, credential exposure).
- Logs only where needed, with secrets and personal data removed.

Never send real credentials, API keys, node credentials, tokens, passwords, personal data or production data.
Use placeholders or test values. We will never ask you for them.

## Coordinated Disclosure

InfraMesh is maintained by a small team and handles reports on a best-effort basis. We do not
guarantee a response time or a fix within a fixed period.

1. **Review** - we confirm the report and may ask for clarification.
2. **Assessment** - we determine the affected versions and components and the impact.
3. **Fix** - the fix is prepared privately where possible and released in a new version.
4. **Advisory** - after a fixed version is available, we publish a GitHub Security Advisory in the
   affected repository, crediting you unless you prefer otherwise. A CVE may be requested through GitHub at that point.

The maintainers decide when a fix and its advisory are published. Please keep the details private
until the advisory is published.
