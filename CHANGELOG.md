# Changelog

This file contains all the notable changes done to the Ballerina RabbitMQ package through the releases.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## Unreleased

### Changed

- [Declare queues and exchanges as durable and non-auto-delete by default](https://github.com/ballerina-platform/ballerina-library/issues/8828). RabbitMQ 4.3+ [denies transient non-exclusive queues by default](https://www.rabbitmq.com/release-information/deprecated-features-list), and [all transient entities will be removed with Mnesia later in the 4.x series](https://github.com/rabbitmq/rabbitmq-server/discussions/13161).
- Move to Ballerina Swan Lake Update 14 (2201.14.2) and Java 25
- Remove the user name from the `url` and `channel` observability tags

### Added

- [Add support for configurable consumer tag with fallback to auto-generated value](https://github.com/ballerina-platform/ballerina-library/issues/8799)
- Propagate the trace context through message headers
- Add the standard event-integration tags to RabbitMQ spans
- Trace `onRequest` replies and transaction commits and rollbacks
- Link acknowledgements, commits and rollbacks to the messages they settle
- Add the `event_*` metrics of the Observability Standard for Event Integrations (`event_total`, `event_bytes_transferred_total`, `event_databinding_duration_seconds`, `event_internal_operation_duration_seconds`, `event_inprogress` and `event_links_active`) alongside the existing `rabbitmq_*` metrics
- Add the module, protocol, type, destination and host tags to the runtime's metrics of RabbitMQ client calls and handlers

### Fixed

- [Fix RabbitMQ consumer tag conflict during service consolidation](https://github.com/ballerina-platform/ballerina-library/issues/8799)
- Add the request's correlation ID to `onRequest` replies
- Allow non-string message header values
- Fix traced calls failing after a listener starts with tracing enabled

## [3.4.0] - 2026-05-21

### Added

- [Add failover and cluster support](https://github.com/ballerina-platform/ballerina-library/issues/8792)

## [3.3.0] - 2025-08-15

### Changed

- [Change acknowledge methods to support acknowledging with delivery tag](https://github.com/ballerina-platform/ballerina-library/issues/8104)

### Added

- [Add message store implementation for RabbitMQ](https://github.com/ballerina-platform/ballerina-library/issues/8099)

### Fixed

- [Fix error in rabbitmq:Listener trying to re-declare the queue internally with mismatching properties](https://github.com/ballerina-platform/ballerina-library/issues/6629)

## [3.0.0] - 2024-05-06

### Changed

- [[#5069] Remove the definition and the usages of the deprecated rabbitmq:Message record](https://github.com/ballerina-platform/ballerina-library/issues/5069)

## [2.10.0] - 2023-09-18

### Changed

- [[#4734] Changed disallowing service level annotations in the compiler plugin](https://github.com/ballerina-platform/ballerina-standard-library/issues/4734)

## [2.7.0] - 2023-04-10

### Changed

- [[#4237] Exit the Listener When Panic Occurred](https://github.com/ballerina-platform/ballerina-standard-library/issues/4237)

# [2.5.0] - 2022-11-29

### Changed

- [API docs updated](https://github.com/ballerina-platform/ballerina-standard-library/issues/3463)

### Fixed

- [Fix error in passing additional arguments when declaring a queue.](https://github.com/ballerina-platform/ballerina-standard-library/issues/3686)

### Added

- [Add support for AnydataMessage in client acknowledgment APIs.](https://github.com/ballerina-platform/ballerina-standard-library/issues/3685)
- [Add support for virtual host configuration in connection config.](https://github.com/ballerina-platform/ballerina-standard-library/issues/3658)

## [2.4.0] - 2022-09-08

### Added

- [Add code-actions to generate rabbitmq:Service template.](https://github.com/ballerina-platform/ballerina-standard-library/issues/2770)
- [Add data-binding support.](https://github.com/ballerina-platform/ballerina-standard-library/issues/2812)
- [Add constraint validation support.](https://github.com/ballerina-platform/ballerina-standard-library/issues/3054)

## [2.2.1] - 2022-03-01

### Changed

- [Mark RabbitMQ service type as distinct.](https://github.com/ballerina-platform/ballerina-standard-library/issues/2398)

### Added

- [Add public cert and private key support for RabbitMQ secure socket.](https://github.com/ballerina-platform/ballerina-standard-library/issues/1470)

### Changed

- Mark close and abort functions in RabbitMQ client as remote

## [1.1.0-alpha9] - 2021-04-22

### Added

- [Add compiler plugin validations for RabbitMQ services.](https://github.com/ballerina-platform/ballerina-standard-library/issues/1236)

## [1.1.0-alpha7] - 2021-04-02

### Changed

- [Change the configurations required to initialize the client and the listener.](https://github.com/ballerina-platform/ballerina-standard-library/issues/1178)
- [Change the `ConnectionConfiguration` in client and listener init to an included record parameter.](https://github.com/ballerina-platform/ballerina-standard-library/issues/1178)
