// Copyright (c) 2026 WSO2 LLC. (http://www.wso2.com).
//
// WSO2 LLC. licenses this file to you under the Apache License,
// Version 2.0 (the "License"); you may not use this file except
// in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied. See the License for the
// specific language governing permissions and limitations
// under the License.

import ballerina/lang.runtime;
import ballerina/observe;
import ballerina/observe.mockextension;
import ballerina/test;

// Observability is on for the whole test run (tests/Config.toml): metrics stay in memory and spans go to the mock
// tracer. Every name here is used only by this file, and metric series are shared with the rest of the suite, so
// counts are asserted as changes from a baseline read before the test.

const OBS_EXCHANGE = "ObsTestExchange";
const OBS_QUEUE = "ObsTestQueue";
const OBS_PULL_QUEUE = "ObsTestPullQueue";
const OBS_BIND_QUEUE = "ObsTestBindQueue";
const OBS_MESSAGES = 3;
const OBS_TX_EXCHANGE = "ObsTestTxExchange";
const OBS_TX_QUEUE = "ObsTestTxQueue";
const OBS_TX_ACK_QUEUE = "ObsTestTxAckQueue";
const OBS_REQUEST_QUEUE = "ObsTestRequestQueue";
const OBS_REPLY_QUEUE = "ObsTestReplyQueue";
const OBS_REQUEUE_QUEUE = "ObsTestRequeueQueue";
const OBS_AUTO_ACK_QUEUE = "ObsTestAutoAckQueue";
// Never declared: the publish to it is made on a closed client, so it never reaches the broker
const OBS_FAILED_EXCHANGE = "ObsTestFailedExchange";
// The default exchange, which an onRequest reply is published to when the request came through it
const DEFAULT_EXCHANGE_TEMPLATE = "amq.default";
// Metric filters of this test's own series. Constants, so a filter can be extended with a spread.
const LISTENER_QUEUE = {"type": "listener", "destination.template": OBS_QUEUE};
const PULL_QUEUE = {"type": "client", "destination.template": OBS_PULL_QUEUE};
const PULL_INFLIGHT = {...PULL_QUEUE, "inprogress.kind": "inflight"};
const REQUEUE_QUEUE = {"type": "client", "destination.template": OBS_REQUEUE_QUEUE};
const AUTO_ACK_QUEUE = {"type": "listener", "destination.template": OBS_AUTO_ACK_QUEUE};

const EVENT_TOTAL = "event_total";
const EVENT_BYTES = "event_bytes_transferred_total";
const EVENT_DATABINDING = "event_databinding_duration_seconds";
const EVENT_INPROGRESS = "event_inprogress";
const EVENT_LINKS = "event_links_active";
const EVENT_INTERNAL_OPERATION = "event_internal_operation_duration_seconds";

final readonly & string[] IDENTITY_TAGS = ["module", "protocol", "type", "server.address", "server.port"];
final readonly & string[] EVENT_TOTAL_TAGS = [...IDENTITY_TAGS, "destination.template", "destination.kind",
    "consumer.group", "destination.partition", "event.stage", "event.outcome", "event.outcome_reason",
    "handler.name", "event.type", "event.backfill"];
final readonly & string[] EVENT_BYTES_TAGS = [...IDENTITY_TAGS, "destination.template", "destination.kind",
    "direction"];
final readonly & string[] EVENT_DATABINDING_TAGS = [...IDENTITY_TAGS, "destination.template", "destination.kind",
    "handler.name", "error.type"];
final readonly & string[] EVENT_INPROGRESS_TAGS = [...IDENTITY_TAGS, "destination.template", "destination.kind",
    "consumer.group", "destination.partition", "inprogress.kind"];
final readonly & string[] EVENT_LINKS_TAGS = [...IDENTITY_TAGS, "destination.template", "link.kind"];
final readonly & string[] EVENT_INTERNAL_OPERATION_TAGS = [...IDENTITY_TAGS, "destination.template",
    "destination.kind", "operation.type", "error.type"];
// Values of one message, which belong on spans and never on a metric
final readonly & string[] EVENT_SCOPED_TAGS = ["event.id", "event.position", "event.size", "event.created",
    "event.key", "event.correlation_id", "event.redelivery_count"];

int obsHandled = 0;
int obsTxAcks = 0;
int obsAutoAcked = 0;
int obsRequests = 0;
// Read by the rollback test, so the transaction block has an explicit commit path too
boolean rollbackObsTransaction = true;
int obsBindHandled = 0;
int obsBindLastPayload = -1;
int obsBindErrors = 0;

Service obsService =
@ServiceConfig {
    queueName: OBS_QUEUE,
    autoAck: false
}
service object {
    remote function onMessage(BytesMessage message, Caller caller) returns error? {
        if message.content.length() > 0 {
            obsHandled += 1;
        }
        check caller->basicAck();
    }
};

Service obsTxAckService =
@ServiceConfig {
    queueName: OBS_TX_ACK_QUEUE,
    autoAck: false
}
service object {
    remote function onMessage(BytesMessage message, Caller caller) returns error? {
        transaction {
            check caller->basicAck();
            check commit;
        }
        if message.content.length() > 0 {
            obsTxAcks += 1;
        }
    }
};

// autoAck defaults to true: the broker settles each message when it delivers it
Service obsAutoAckService =
@ServiceConfig {
    queueName: OBS_AUTO_ACK_QUEUE
}
service object {
    remote function onMessage(BytesMessage message) {
        if message.content.length() > 0 {
            obsAutoAcked += 1;
        }
    }
};

Service obsRequestService =
@ServiceConfig {
    queueName: OBS_REQUEST_QUEUE
}
service object {
    remote function onRequest(BytesMessage message) returns string|error {
        obsRequests += 1;
        return "reply-to-" + check 'string:fromBytes(message.content);
    }
};

Service obsBindService =
@ServiceConfig {
    queueName: OBS_BIND_QUEUE
}
service object {
    remote function onMessage(int payload) {
        // Only a payload that bound reaches here; the test sends none
        obsBindLastPayload = payload;
        obsBindHandled += 1;
    }

    remote function onError(BytesMessage message, Error err) {
        if message.content.length() > 0 && err is PayloadBindingError {
            obsBindErrors += 1;
        }
    }
};

@test:Config {
    groups: ["observability"]
}
function testObservabilityListenerMetrics() returns error? {
    Client publisher = check new (DEFAULT_HOST, DEFAULT_PORT);
    check publisher->exchangeDeclare(OBS_EXCHANGE, DIRECT_EXCHANGE);
    check publisher->queueDeclare(OBS_QUEUE);
    check publisher->queuePurge(OBS_QUEUE);
    check publisher->queueBind(OBS_QUEUE, OBS_EXCHANGE, OBS_QUEUE);

    float receivedBefore = sumOf(EVENT_TOTAL, {...LISTENER_QUEUE, "event.stage": "received"});
    float settledBefore = sumOf(EVENT_TOTAL, {...LISTENER_QUEUE, "event.stage": "settled",
        "event.outcome": "accepted", "handler.name": "onMessage"});
    float linksBefore = sumOf(EVENT_LINKS, {"type": "listener"});

    Listener obsListener = check new (DEFAULT_HOST, DEFAULT_PORT);
    test:assertEquals(sumOf(EVENT_LINKS, {"type": "listener"}), linksBefore + 1.0,
            msg = "A new listener connection must count as an active link.");
    check obsListener.attach(obsService);
    check obsListener.'start();

    foreach int i in 1 ... OBS_MESSAGES {
        check publisher->publishMessage({content: string `obs-message-${i}`.toBytes(), exchange: OBS_EXCHANGE,
            routingKey: OBS_QUEUE});
    }
    test:assertTrue(waitUntil(() => obsHandled >= OBS_MESSAGES), msg = "The listener did not get every message.");
    test:assertTrue(waitUntil(() => sumOf(EVENT_TOTAL, {...LISTENER_QUEUE, "event.stage": "settled"})
            >= settledBefore + <float>OBS_MESSAGES), msg = "The settlements were not counted.");

    test:assertEquals(sumOf(EVENT_TOTAL, {"type": "client", "destination.template": OBS_EXCHANGE,
        "destination.kind": "exchange", "event.stage": "published", "event.outcome": "success"}),
            <float>OBS_MESSAGES, msg = "Each publish must count once.");
    test:assertEquals(sumOf(EVENT_TOTAL, {...LISTENER_QUEUE, "event.stage": "received", "event.outcome": "success"})
            - receivedBefore, <float>OBS_MESSAGES, msg = "Each delivery must count once.");
    test:assertEquals(sumOf(EVENT_TOTAL, {...LISTENER_QUEUE, "event.stage": "settled", "event.outcome": "accepted",
        "handler.name": "onMessage"}) - settledBefore, <float>OBS_MESSAGES, msg = "Each ack must count once.");
    test:assertTrue(sumOf(EVENT_BYTES, {"destination.template": OBS_EXCHANGE, "direction": "outbound"}) > 0.0,
            msg = "Outbound bytes were not counted.");
    test:assertTrue(sumOf(EVENT_BYTES, {...LISTENER_QUEUE, "direction": "inbound"}) > 0.0,
            msg = "Inbound bytes were not counted.");
    test:assertTrue(findMetrics(EVENT_DATABINDING, {...LISTENER_QUEUE, "handler.name": "onMessage",
        "error.type": "none"}).length() > 0, msg = "The listener's data binding was not timed.");
    test:assertEquals(sumOf(EVENT_INPROGRESS, {...LISTENER_QUEUE, "inprogress.kind": "inflight"}), 0.0,
            msg = "Acknowledged messages must leave the in-flight count.");

    observe:Metric[] handlerRequests = findMetrics("requests_total", {"module": "rabbitmq", "type": "listener",
        "destination.template": OBS_QUEUE});
    test:assertTrue(handlerRequests.length() > 0, msg = "The handler's runtime metrics lack the connector tags.");
    foreach observe:Metric metric in handlerRequests {
        test:assertTrue(metric.tags.hasKey("protocol") && metric.tags.hasKey("host"),
                msg = "The handler's runtime metrics lack the protocol or host tag.");
    }
    test:assertTrue(findMetrics("requests_total", {"module": "rabbitmq", "type": "client",
        "destination.template": OBS_EXCHANGE}).length() > 0,
            msg = "The publish calls' runtime metrics lack the connector tags.");

    check obsListener.gracefulStop();
    test:assertEquals(sumOf(EVENT_LINKS, {"type": "listener"}), linksBefore,
            msg = "A stopped listener must not count as an active link.");
    check publisher->close();
}

@test:Config {
    groups: ["observability"]
}
function testObservabilityClientPullMetrics() returns error? {
    Client puller = check new (DEFAULT_HOST, DEFAULT_PORT);
    check puller->queueDeclare(OBS_PULL_QUEUE);
    check puller->queuePurge(OBS_PULL_QUEUE);
    float receivedBefore = sumOf(EVENT_TOTAL, {...PULL_QUEUE, "event.stage": "received"});
    float acceptedBefore = sumOf(EVENT_TOTAL, {...PULL_QUEUE, "event.stage": "settled", "event.outcome": "accepted"});
    float rejectedBefore = sumOf(EVENT_TOTAL, {...PULL_QUEUE, "event.stage": "settled", "event.outcome": "rejected"});
    float releasedBefore = sumOf(EVENT_TOTAL, {...PULL_QUEUE, "event.stage": "settled", "event.outcome": "released"});
    float inflightBefore = sumOf(EVENT_INPROGRESS, PULL_INFLIGHT);

    foreach int i in 1 ... 3 {
        check puller->publishMessage({content: string `pull-${i}`.toBytes(), routingKey: OBS_PULL_QUEUE});
    }
    BytesMessage first = check puller->consumeMessage(OBS_PULL_QUEUE, false);
    BytesMessage second = check puller->consumeMessage(OBS_PULL_QUEUE, false);
    BytesMessage third = check puller->consumeMessage(OBS_PULL_QUEUE, false);
    test:assertEquals(sumOf(EVENT_INPROGRESS, PULL_INFLIGHT) - inflightBefore, 3.0,
            msg = "Unacknowledged pulls must count in flight.");

    check puller->basicAck(first);
    check puller->basicNack(second, requeue = false);
    test:assertEquals(sumOf(EVENT_INPROGRESS, PULL_INFLIGHT) - inflightBefore, 1.0,
            msg = "Settled pulls must leave the in-flight count.");
    test:assertEquals(sumOf(EVENT_TOTAL, {...PULL_QUEUE, "event.stage": "received"}) - receivedBefore, 3.0);
    test:assertEquals(sumOf(EVENT_TOTAL, {...PULL_QUEUE, "event.stage": "settled", "event.outcome": "accepted"})
            - acceptedBefore, 1.0, msg = "An ack must count as accepted.");
    test:assertEquals(sumOf(EVENT_TOTAL, {...PULL_QUEUE, "event.stage": "settled", "event.outcome": "rejected"})
            - rejectedBefore, 1.0, msg = "A nack without requeue must count as rejected.");
    test:assertTrue(findMetrics(EVENT_DATABINDING, {...PULL_QUEUE, "handler.name": "none", "error.type": "none"})
            .length() > 0, msg = "The client pull's data binding was not timed.");

    // Closing the client gives the unsettled message back to the queue, and nothing counts it again
    test:assertEquals(third.content, "pull-3".toBytes());
    check puller->close();
    test:assertEquals(sumOf(EVENT_INPROGRESS, PULL_INFLIGHT), inflightBefore,
            msg = "A closed client must leave no message in flight.");
    test:assertEquals(sumOf(EVENT_TOTAL, {...PULL_QUEUE, "event.stage": "settled", "event.outcome": "released"})
            - releasedBefore, 1.0, msg = "A close must release the unsettled message once.");
}

@test:Config {
    groups: ["observability"]
}
function testObservabilityBindingFailure() returns error? {
    Client publisher = check new (DEFAULT_HOST, DEFAULT_PORT);
    check publisher->queueDeclare(OBS_BIND_QUEUE);
    check publisher->queuePurge(OBS_BIND_QUEUE);
    Listener bindListener = check new (DEFAULT_HOST, DEFAULT_PORT);
    check bindListener.attach(obsBindService);
    check bindListener.'start();
    map<string> skipped = {"type": "listener", "destination.template": OBS_BIND_QUEUE, "event.stage": "received",
        "event.outcome": "skipped", "event.outcome_reason": "validation_failed", "handler.name": "onMessage"};
    float skippedBefore = sumOf(EVENT_TOTAL, skipped);

    check publisher->publishMessage({content: "not-an-int".toBytes(), routingKey: OBS_BIND_QUEUE});
    test:assertTrue(waitUntil(() => obsBindErrors >= 1), msg = "onError did not get the binding failure.");
    test:assertEquals(obsBindHandled, 0, msg = "A payload that cannot be bound must not reach onMessage.");
    test:assertEquals(obsBindLastPayload, -1, msg = "onMessage must not get a value for an unbound payload.");
    test:assertTrue(findMetrics(EVENT_DATABINDING, {"type": "listener", "destination.template": OBS_BIND_QUEUE,
        "handler.name": "onMessage", "error.type": "PayloadBindingError"}).length() > 0,
            msg = "The binding failure's error type was not recorded.");
    test:assertEquals(sumOf(EVENT_TOTAL, skipped) - skippedBefore, 1.0,
            msg = "A payload that cannot be bound must count once as received skipped with validation_failed.");

    check bindListener.gracefulStop();
    check publisher->close();
}

// The settlement and publish outcomes the other tests do not reach: a nack with requeue, a publish that fails, and
// an auto-ack listener.
@test:Config {
    groups: ["observability"]
}
function testObservabilitySettlementOutcomes() returns error? {
    Client puller = check new (DEFAULT_HOST, DEFAULT_PORT);
    check puller->queueDeclare(OBS_REQUEUE_QUEUE);
    check puller->queuePurge(OBS_REQUEUE_QUEUE);
    map<string> released = {...REQUEUE_QUEUE, "event.stage": "settled", "event.outcome": "released"};
    map<string> inflight = {...REQUEUE_QUEUE, "inprogress.kind": "inflight"};
    float releasedBefore = sumOf(EVENT_TOTAL, released);
    float inflightBefore = sumOf(EVENT_INPROGRESS, inflight);

    check puller->publishMessage({content: "requeue-me".toBytes(), routingKey: OBS_REQUEUE_QUEUE});
    BytesMessage message = check puller->consumeMessage(OBS_REQUEUE_QUEUE, false);
    check puller->basicNack(message, requeue = true);
    test:assertEquals(sumOf(EVENT_TOTAL, released) - releasedBefore, 1.0,
            msg = "A nack with requeue must count as released.");
    test:assertEquals(sumOf(EVENT_INPROGRESS, inflight), inflightBefore,
            msg = "A requeued message must leave the in-flight count.");
    check puller->queuePurge(OBS_REQUEUE_QUEUE);
    check puller->close();

    // A publish on a closed client fails before it reaches the broker
    map<string> failed = {"type": "client", "destination.template": OBS_FAILED_EXCHANGE, "event.stage": "published",
        "event.outcome": "failure"};
    float failedBefore = sumOf(EVENT_TOTAL, failed);
    Error? failedPublish = puller->publishMessage({content: "too-late".toBytes(), exchange: OBS_FAILED_EXCHANGE,
        routingKey: "none"});
    test:assertTrue(failedPublish is Error, msg = "A publish on a closed client must fail.");
    test:assertEquals(sumOf(EVENT_TOTAL, failed) - failedBefore, 1.0, msg = "A failed publish must count as failure.");
    test:assertEquals(sumOf(EVENT_TOTAL, {"type": "client", "destination.template": OBS_FAILED_EXCHANGE,
        "event.stage": "published", "event.outcome": "success"}), 0.0, msg = "A failed publish is not a success.");

    // An auto-ack listener: the broker settles each message on delivery, so it is accepted and never in flight
    Client publisher = check new (DEFAULT_HOST, DEFAULT_PORT);
    check publisher->queueDeclare(OBS_AUTO_ACK_QUEUE);
    check publisher->queuePurge(OBS_AUTO_ACK_QUEUE);
    map<string> accepted = {...AUTO_ACK_QUEUE, "event.stage": "settled", "event.outcome": "accepted",
        "handler.name": "onMessage"};
    float acceptedBefore = sumOf(EVENT_TOTAL, accepted);
    Listener autoListener = check new (DEFAULT_HOST, DEFAULT_PORT);
    check autoListener.attach(obsAutoAckService);
    check autoListener.'start();
    foreach int i in 1 ... 2 {
        check publisher->publishMessage({content: string `auto-${i}`.toBytes(), routingKey: OBS_AUTO_ACK_QUEUE});
    }
    test:assertTrue(waitUntil(() => obsAutoAcked >= 2), msg = "The auto-ack listener did not get both messages.");
    test:assertEquals(sumOf(EVENT_TOTAL, accepted) - acceptedBefore, 2.0,
            msg = "Each auto-ack delivery must count as accepted once.");
    test:assertEquals(sumOf(EVENT_INPROGRESS, {...AUTO_ACK_QUEUE, "inprogress.kind": "inflight"}), 0.0,
            msg = "An auto-ack delivery is never in flight.");
    check autoListener.gracefulStop();
    check publisher->close();
}

// On a transacted channel the broker applies publishes and acknowledgements at the commit, so their metrics wait
// for it, and a rollback counts nothing.
@test:Config {
    groups: ["observability"]
}
function testObservabilityTransactionMetrics() returns error? {
    Client txClient = check new (DEFAULT_HOST, DEFAULT_PORT);
    check txClient->exchangeDeclare(OBS_TX_EXCHANGE, DIRECT_EXCHANGE);
    check txClient->queueDeclare(OBS_TX_QUEUE);
    check txClient->queuePurge(OBS_TX_QUEUE);
    check txClient->queueBind(OBS_TX_QUEUE, OBS_TX_EXCHANGE, OBS_TX_QUEUE);
    map<string> published = {"type": "client", "destination.template": OBS_TX_EXCHANGE,
        "event.stage": "published", "event.outcome": "success"};

    float beforeCommit = sumOf(EVENT_TOTAL, published);
    float duringTransaction = -1.0;
    transaction {
        foreach int i in 1 ... 2 {
            check txClient->publishMessage({content: string `tx-${i}`.toBytes(), exchange: OBS_TX_EXCHANGE,
                routingKey: OBS_TX_QUEUE});
        }
        duringTransaction = sumOf(EVENT_TOTAL, published);
        check commit;
    }
    test:assertEquals(duringTransaction, beforeCommit, msg = "Publishes in a transaction must wait for the commit.");
    test:assertEquals(sumOf(EVENT_TOTAL, published), beforeCommit + 2.0,
            msg = "A commit must count each publish in it once.");

    float beforeRollback = sumOf(EVENT_TOTAL, published);
    transaction {
        check txClient->publishMessage({content: "rolled-back".toBytes(), exchange: OBS_TX_EXCHANGE,
            routingKey: OBS_TX_QUEUE});
        if rollbackObsTransaction {
            rollback;
        } else {
            check commit;
        }
    }
    test:assertEquals(sumOf(EVENT_TOTAL, published), beforeRollback,
            msg = "A rolled back publish must not be counted.");
    check txClient->close();

    // The broker agrees: the two committed messages arrived and the rolled back one did not
    Client reader = check new (DEFAULT_HOST, DEFAULT_PORT);
    int delivered = 0;
    BytesMessage|Error next = reader->consumeMessage(OBS_TX_QUEUE);
    while next is BytesMessage {
        delivered += 1;
        next = reader->consumeMessage(OBS_TX_QUEUE);
    }
    test:assertEquals(delivered, 2,
            msg = "The broker must hold the two committed messages and not the rolled back one.");

    // Acknowledgements inside a transaction: each counts as accepted once, at the latest when it commits
    check reader->queueDeclare(OBS_TX_ACK_QUEUE);
    check reader->queuePurge(OBS_TX_ACK_QUEUE);
    map<string> accepted = {"type": "listener", "destination.template": OBS_TX_ACK_QUEUE, "event.stage": "settled",
        "event.outcome": "accepted", "handler.name": "onMessage"};
    float acceptedBefore = sumOf(EVENT_TOTAL, accepted);
    Listener txListener = check new (DEFAULT_HOST, DEFAULT_PORT);
    check txListener.attach(obsTxAckService);
    check txListener.'start();
    foreach int i in 1 ... 2 {
        check reader->publishMessage({content: string `tx-ack-${i}`.toBytes(), routingKey: OBS_TX_ACK_QUEUE});
    }
    test:assertTrue(waitUntil(() => obsTxAcks >= 2), msg = "The listener did not get both messages.");
    test:assertTrue(waitUntil(() => sumOf(EVENT_TOTAL, accepted) >= acceptedBefore + 2.0),
            msg = "The committed acknowledgements were not counted.");
    test:assertEquals(sumOf(EVENT_TOTAL, accepted), acceptedBefore + 2.0,
            msg = "Each committed acknowledgement must count once.");
    test:assertEquals(sumOf(EVENT_INPROGRESS, {"type": "listener", "destination.template": OBS_TX_ACK_QUEUE,
        "inprogress.kind": "inflight"}), 0.0, msg = "Committed acknowledgements must leave the in-flight count.");
    check txListener.gracefulStop();
    check reader->close();
}

// The listener publishes the reply to an onRequest handler itself, so the reply is counted as the listener's
// publish and timed as an internal operation.
@test:Config {
    groups: ["observability"]
}
function testObservabilityRequestReplyMetrics() returns error? {
    Client requester = check new (DEFAULT_HOST, DEFAULT_PORT);
    check requester->queueDeclare(OBS_REQUEST_QUEUE);
    check requester->queuePurge(OBS_REQUEST_QUEUE);
    check requester->queueDeclare(OBS_REPLY_QUEUE);
    check requester->queuePurge(OBS_REPLY_QUEUE);
    map<string> replies = {"type": "listener", "destination.template": DEFAULT_EXCHANGE_TEMPLATE,
        "event.stage": "published", "event.outcome": "success"};
    float repliesBefore = sumOf(EVENT_TOTAL, replies);

    Listener requestListener = check new (DEFAULT_HOST, DEFAULT_PORT);
    check requestListener.attach(obsRequestService);
    check requestListener.'start();
    check requester->publishMessage({content: "ping".toBytes(), routingKey: OBS_REQUEST_QUEUE,
        properties: {replyTo: OBS_REPLY_QUEUE}});
    test:assertTrue(waitUntil(() => obsRequests >= 1), msg = "onRequest did not get the request.");
    test:assertTrue(waitUntil(() => sumOf(EVENT_TOTAL, replies) >= repliesBefore + 1.0),
            msg = "The reply was not counted as published.");

    BytesMessage reply = check requester->consumeMessage(OBS_REPLY_QUEUE);
    test:assertEquals(check 'string:fromBytes(reply.content), "reply-to-ping");
    test:assertEquals(sumOf(EVENT_TOTAL, replies) - repliesBefore, 1.0, msg = "The reply must count once.");
    test:assertTrue(sumOf(EVENT_BYTES, {"type": "listener", "destination.template": DEFAULT_EXCHANGE_TEMPLATE,
        "direction": "outbound"}) > 0.0, msg = "The reply's outbound bytes were not counted.");
    test:assertTrue(findMetrics(EVENT_INTERNAL_OPERATION, {"type": "listener",
        "destination.template": DEFAULT_EXCHANGE_TEMPLATE, "operation.type": "publish", "error.type": "none"})
            .length() > 0, msg = "The reply was not timed as an internal operation.");

    check requestListener.gracefulStop();
    check requester->close();
}

@test:Config {
    groups: ["observability"],
    dependsOn: [testObservabilityListenerMetrics, testObservabilityClientPullMetrics,
        testObservabilityBindingFailure, testObservabilityTransactionMetrics, testObservabilityRequestReplyMetrics]
}
function testObservabilityMetricTagSets() {
    map<readonly & string[]> tagSets = {
        [EVENT_TOTAL]: EVENT_TOTAL_TAGS,
        [EVENT_BYTES]: EVENT_BYTES_TAGS,
        [EVENT_DATABINDING]: EVENT_DATABINDING_TAGS,
        [EVENT_INPROGRESS]: EVENT_INPROGRESS_TAGS,
        [EVENT_LINKS]: EVENT_LINKS_TAGS,
        [EVENT_INTERNAL_OPERATION]: EVENT_INTERNAL_OPERATION_TAGS
    };
    foreach [string, readonly & string[]] [name, expected] in tagSets.entries() {
        observe:Metric[] metrics = findMetrics(name, {"module": "rabbitmq"});
        test:assertTrue(metrics.length() > 0, msg = string `No ${name} series was found.`);
        string[] expectedKeys = [...expected];
        foreach observe:Metric metric in metrics {
            test:assertEquals(metric.tags.keys().sort(), expectedKeys.sort(),
                    msg = string `${name} has another tag set: ${metric.tags.toString()}`);
        }
    }
    foreach observe:Metric metric in observe:getAllMetrics() {
        foreach string tag in EVENT_SCOPED_TAGS {
            test:assertFalse(metric.tags.hasKey(tag), msg = string `${metric.name} carries the event tag ${tag}.`);
        }
    }
}

// The mock tracer cannot return spans in a GraalVM native image, so the span tests run on the JVM only.
@test:Config {
    groups: ["observability", "observability-spans"],
    dependsOn: [testObservabilityListenerMetrics]
}
function testObservabilityHandlerSpans() {
    mockextension:Span[] spans = finishedSpans();
    string[] publishSpanIds = from mockextension:Span span in spans
        where span.operationName.endsWith("Client:publishMessage")
            && span.tags["destination.template"] == OBS_EXCHANGE
        select span.spanId;
    mockextension:Span[] handlerSpans = from mockextension:Span span in spans
        where span.operationName.endsWith(":onMessage") && span.tags["destination.template"] == OBS_QUEUE
        select span;
    test:assertEquals(publishSpanIds.length(), OBS_MESSAGES, msg = "Each publish must have a span.");
    // Every delivery, not only the first, carries the connector's tags. The mock tracer propagates no trace context
    // through message headers, so that a handler span is the child of its publish span is checked against Jaeger.
    test:assertEquals(handlerSpans.length(), OBS_MESSAGES,
            msg = string `Each delivery must have a handler span; spans seen: ${spanSummary(spans)}`);
    foreach mockextension:Span span in handlerSpans {
        test:assertEquals(span.tags["module"], "rabbitmq");
        test:assertEquals(span.tags["type"], "listener");
        test:assertEquals(span.tags["handler.name"], "onMessage");
        test:assertTrue(span.tags.hasKey("event.position"), msg = "The handler span lacks the delivery tag.");
    }
    string[] handlerSpanIds = from mockextension:Span span in handlerSpans select span.spanId;
    mockextension:Span[] ackSpans = from mockextension:Span span in spans
        where span.operationName.endsWith("Caller:basicAck") && span.tags["event.stage"] == "settled"
            && handlerSpanIds.indexOf(span.parentId) != ()
        select span;
    test:assertEquals(ackSpans.length(), OBS_MESSAGES, msg = "Each ack must be a settled child of its handler.");
    foreach mockextension:Span span in ackSpans {
        test:assertEquals(span.tags["event.outcome"], "accepted");
    }
}

// Handler spans are filed under the generated name of their service, which depends on the order of every
// service in the test package, and client spans under the calling module; read them all.
isolated function finishedSpans() returns mockextension:Span[] {
    mockextension:Span[] spans = [];
    string[] serviceNames = ["Ballerina", "ballerinax/rabbitmq", "rabbitmq"];
    foreach int i in 0 ... 63 {
        serviceNames.push(string `ballerinax_rabbitmq_svc_${i}`);
    }
    foreach string serviceName in serviceNames {
        spans.push(...mockextension:getFinishedSpans(serviceName));
    }
    return spans;
}

isolated function spanSummary(mockextension:Span[] spans) returns string {
    string[] lines = from mockextension:Span span in spans
        where span.operationName.includes("rabbitmq") || span.operationName.endsWith(":onMessage")
        select string `${span.operationName}(${span.spanId}<-${span.parentId}, ${
            span.tags["destination.template"] ?: "-"})`;
    return string:'join("; ", ...lines);
}

function findMetrics(string name, map<string> tags) returns observe:Metric[] {
    observe:Metric[] found = [];
    foreach observe:Metric metric in observe:getAllMetrics() {
        if metric.name == name && hasTags(metric.tags, tags) {
            found.push(metric);
        }
    }
    return found;
}

isolated function hasTags(map<string> actual, map<string> expected) returns boolean {
    foreach [string, string] [key, value] in expected.entries() {
        if actual[key] != value {
            return false;
        }
    }
    return true;
}

function sumOf(string name, map<string> tags) returns float {
    float total = 0.0;
    foreach observe:Metric metric in findMetrics(name, tags) {
        int|float value = metric.value;
        total += value is int ? <float>value : value;
    }
    return total;
}

function waitUntil(function () returns boolean condition, decimal timeoutSeconds = 15) returns boolean {
    decimal waited = 0;
    while !condition() {
        if waited >= timeoutSeconds {
            return false;
        }
        runtime:sleep(0.2);
        waited += 0.2d;
    }
    return true;
}
