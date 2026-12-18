/*
 * Copyright (c) 2026, WSO2 LLC. (https://www.wso2.com).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package io.ballerina.stdlib.rabbitmq.observability;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.Recoverable;
import com.rabbitmq.client.RecoveryListener;
import com.rabbitmq.client.ShutdownListener;
import com.rabbitmq.client.ShutdownSignalException;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.stdlib.rabbitmq.util.ChannelUtils;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests the bookkeeping behind the {@code event_*} metrics: server parsing, outcome mapping, in-flight tracking and
 * transactions. Metrics are disabled in unit tests, so only the bookkeeping runs.
 */
public class RabbitMQEventObserverTest {

    private static final int LIMIT = RabbitMQEventConstants.MAX_TRACKED_DELIVERIES;

    @Test
    public void testServerIsLowerCasedWithoutSchemeOrCredentials() {
        Assert.assertEquals(RabbitMQEventObserver.parseServer("Broker.Example.COM", 5672),
                new String[]{"broker.example.com", "5672"});
        Assert.assertEquals(RabbitMQEventObserver.parseServer("amqps://user:secret@Broker:5671/vhost", 5671),
                new String[]{"broker", "5671"});
        Assert.assertEquals(RabbitMQEventObserver.parseServer("::1", 5672), new String[]{"::1", "5672"});
        Assert.assertEquals(RabbitMQEventObserver.parseServer("user@localhost", 5672),
                new String[]{"localhost", "5672"});
    }

    @Test
    public void testServerHandlesIpv6AndDefaults() {
        Assert.assertEquals(RabbitMQEventObserver.parseServer("[::1]", 5672), new String[]{"::1", "5672"});
        Assert.assertEquals(RabbitMQEventObserver.parseServer("localhost", 0), new String[]{"localhost", "5672"});
        Assert.assertEquals(RabbitMQEventObserver.parseServer(" ", 5672), new String[]{"none", "none"});
        Assert.assertEquals(RabbitMQEventObserver.parseServer(null, 5672), new String[]{"none", "none"});
    }

    @Test
    public void testDestinationTemplates() {
        Assert.assertEquals(RabbitMQEventObserver.queueTemplate("amq.gen-JzTY20BRgKO-HjmUJj0wLg"), "amq.gen-*");
        Assert.assertEquals(RabbitMQEventObserver.queueTemplate("orders"), "orders");
        Assert.assertEquals(RabbitMQEventObserver.queueTemplate(""), "none");
        Assert.assertEquals(RabbitMQEventObserver.exchangeTemplate(""), "amq.default");
        Assert.assertEquals(RabbitMQEventObserver.exchangeTemplate("events"), "events");
    }

    @Test
    public void testNackOutcome() {
        Assert.assertEquals(ChannelUtils.nackOutcome(true), RabbitMQEventConstants.OUTCOME_RELEASED);
        Assert.assertEquals(ChannelUtils.nackOutcome(false), RabbitMQEventConstants.OUTCOME_REJECTED);
    }

    @Test
    public void testErrorType() {
        Assert.assertEquals(RabbitMQEventObserver.errorType(null), "none");
        Assert.assertEquals(RabbitMQEventObserver.errorType(new IOException()), "IOException");
        Assert.assertEquals(RabbitMQEventObserver.errorType(new RuntimeException() { }), "_OTHER");
    }

    @Test
    public void testManualAckDeliveryIsInFlightUntilSettled() {
        RabbitMQEventObserver observer = observer();
        observer.received("orders", 10, 1, false, "onMessage");
        observer.received("orders", 10, 2, false, "onMessage");
        Assert.assertEquals(observer.inflight(), 2);
        Assert.assertEquals(observer.destinationOf(1), "orders");

        observer.settled(1, false, RabbitMQEventConstants.OUTCOME_ACCEPTED);
        Assert.assertEquals(observer.inflight(), 1);
        Assert.assertEquals(observer.destinationOf(1), "none");
    }

    @Test
    public void testAutoAckDeliveryIsNotInFlight() {
        RabbitMQEventObserver observer = observer();
        observer.received("orders", 10, 1, true, null);
        Assert.assertEquals(observer.inflight(), 0);
    }

    @Test
    public void testMultipleSettlementCoversEarlierDeliveries() {
        RabbitMQEventObserver observer = observer();
        for (long tag = 1; tag <= 5; tag++) {
            observer.received("orders", 10, tag, false, null);
        }
        observer.settled(3, true, RabbitMQEventConstants.OUTCOME_ACCEPTED);
        Assert.assertEquals(observer.inflight(), 2);

        // Tag 0 with multiple settles every outstanding delivery
        observer.settled(0, true, RabbitMQEventConstants.OUTCOME_REJECTED);
        Assert.assertEquals(observer.inflight(), 0);
    }

    @Test
    public void testDeliveriesPastTheLimitAreStillCountedWhenSettled() {
        RabbitMQEventObserver observer = observer();
        for (long tag = 1; tag <= LIMIT + 2; tag++) {
            observer.received("orders", 1, tag, false, null);
        }
        Assert.assertEquals(observer.inflight(), LIMIT);
        Assert.assertEquals(observer.untracked(), 2);

        observer.settled(LIMIT + 1, false, RabbitMQEventConstants.OUTCOME_ACCEPTED);
        Assert.assertEquals(observer.untracked(), 1);

        // A failed settlement of an untracked tag counts nothing: the tag may never have existed
        observer.ackFailed(LIMIT + 2, false);
        Assert.assertEquals(observer.untracked(), 1);

        observer.settled(LIMIT + 2, true, RabbitMQEventConstants.OUTCOME_ACCEPTED);
        Assert.assertEquals(observer.untracked(), 0);
        Assert.assertEquals(observer.inflight(), 0);
    }

    @Test
    public void testFailedSettlementReleasesTrackedDeliveries() {
        RabbitMQEventObserver observer = observer();
        observer.received("orders", 10, 1, false, null);
        observer.ackFailed(1, false);
        Assert.assertEquals(observer.inflight(), 0);
    }

    @Test
    public void testSettlementAfterCloseIsNotCountedAgain() {
        RabbitMQEventObserver observer = observer();
        for (long tag = 1; tag <= LIMIT + 1; tag++) {
            observer.received("orders", 1, tag, false, null);
        }
        observer.closed();
        Assert.assertEquals(observer.inflight(), 0);
        Assert.assertEquals(observer.untracked(), 0);

        observer.settled(1, false, RabbitMQEventConstants.OUTCOME_ACCEPTED);
        observer.received("orders", 1, LIMIT + 2, false, null);
        Assert.assertEquals(observer.inflight(), 0);
        Assert.assertEquals(observer.untracked(), 0);
    }

    @Test
    public void testLostChannelReleasesDeliveriesAndKeepsTracking() {
        RabbitMQEventObserver observer = observer();
        observer.received("orders", 10, 1, false, null);
        observer.received("orders", 10, 2, false, null);
        observer.channelLost();
        Assert.assertEquals(observer.inflight(), 0);

        // A recovered channel restarts its delivery tags
        observer.received("orders", 10, 1, false, null);
        Assert.assertEquals(observer.inflight(), 1);
    }

    @Test
    public void testDisabledObserverTracksNothing() {
        RabbitMQEventObserver observer = new RabbitMQEventObserver(false, RabbitMQEventConstants.TYPE_CLIENT,
                "localhost", 5672);
        observer.received("orders", 10, 1, false, null);
        Assert.assertEquals(observer.inflight(), 0);
        Assert.assertEquals(RabbitMQEventObserver.of(null).getType(), RabbitMQEventConstants.TYPE_CLIENT);
    }

    @Test
    public void testCommitSettlesTheTransactionsAcknowledgements() {
        RabbitMQEventObserver observer = observer();
        observer.received("orders", 10, 1, false, "onMessage");
        RabbitMQEventTransaction transaction = new RabbitMQEventTransaction();
        transaction.settled(observer, 1, false, RabbitMQEventConstants.OUTCOME_ACCEPTED);
        transaction.published(observer, "events", 20);
        Assert.assertEquals(observer.inflight(), 1);

        transaction.end(true, false);
        Assert.assertEquals(observer.inflight(), 0);
        Assert.assertEquals(transaction.pending(), 0);
    }

    @Test
    public void testFailedCommitReleasesTheTransactionsDeliveries() {
        RabbitMQEventObserver observer = observer();
        observer.received("orders", 10, 1, false, null);
        RabbitMQEventTransaction transaction = new RabbitMQEventTransaction();
        transaction.settled(observer, 1, false, RabbitMQEventConstants.OUTCOME_ACCEPTED);

        transaction.end(true, true);
        Assert.assertEquals(observer.inflight(), 0);
    }

    @Test
    public void testRollbackLeavesDeliveriesInFlight() {
        RabbitMQEventObserver observer = observer();
        observer.received("orders", 10, 1, false, null);
        RabbitMQEventTransaction transaction = new RabbitMQEventTransaction();
        transaction.settled(observer, 1, false, RabbitMQEventConstants.OUTCOME_ACCEPTED);
        transaction.published(observer, "events", 20);

        transaction.end(false, false);
        Assert.assertEquals(observer.inflight(), 1);
        Assert.assertEquals(transaction.pending(), 0);
    }

    @Test
    public void testTransactionSettlementPastTheLimitIsCountedAtOnce() {
        RabbitMQEventObserver observer = observer();
        observer.received("orders", 10, LIMIT + 1, false, null);
        RabbitMQEventTransaction transaction = new RabbitMQEventTransaction();
        for (long tag = 1; tag <= LIMIT; tag++) {
            transaction.settled(observer, tag, false, RabbitMQEventConstants.OUTCOME_ACCEPTED);
        }
        transaction.settled(observer, LIMIT + 1, false, RabbitMQEventConstants.OUTCOME_ACCEPTED);
        Assert.assertEquals(observer.inflight(), 0);
        Assert.assertEquals(transaction.pending(), LIMIT);
    }

    @Test
    public void testLinkFollowsConnectionShutdownAndRecovery() {
        FakeConnection connection = new FakeConnection();
        FakeChannel channel = new FakeChannel();
        RabbitMQEventObserver observer = observer();
        observer.listen(connection.proxy(), channel.proxy());
        Assert.assertEquals(observer.linkState(), "NEW");

        observer.linkState(true);
        Assert.assertEquals(observer.linkState(), "UP");
        // Closing the connection on purpose is not a lost link
        connection.shutdown(true);
        Assert.assertEquals(observer.linkState(), "UP");
        connection.shutdown(false);
        Assert.assertEquals(observer.linkState(), "DOWN");
        connection.recover();
        Assert.assertEquals(observer.linkState(), "UP");

        observer.closed();
        Assert.assertEquals(observer.linkState(), "CLOSED");
        // Nothing reopens a closed link
        connection.recover();
        observer.linkState(false);
        Assert.assertEquals(observer.linkState(), "CLOSED");
    }

    @Test
    public void testChannelShutdownReleasesOnlyWhenNotRequested() {
        FakeChannel channel = new FakeChannel();
        RabbitMQEventObserver observer = observer();
        observer.listen(null, channel.proxy());
        observer.received("orders", 10, 1, false, null);

        channel.shutdown(true);
        Assert.assertEquals(observer.inflight(), 1, "A channel the application closes is handled by closed().");
        channel.shutdown(false);
        Assert.assertEquals(observer.inflight(), 0, "A lost channel gives its messages back to the queue.");
    }

    @Test
    public void testDeliveryHandledAfterChannelLossIsNotTracked() {
        FakeChannel channel = new FakeChannel();
        RabbitMQEventObserver observer = observer();
        observer.listen(null, channel.proxy());
        channel.shutdown(false);

        // Already queued in the client when the channel went down; the broker has requeued it
        observer.received("orders", 10, 5, false, "onMessage");
        Assert.assertEquals(observer.inflight(), 0);

        // A recovered channel restarts its delivery tags and is tracked again
        channel.recover();
        observer.received("orders", 10, 1, false, "onMessage");
        Assert.assertEquals(observer.inflight(), 1);
    }

    @Test
    public void testChannelLossDuringTrackingDrainsTheDelivery() throws InterruptedException {
        RabbitMQEventObserver observer = observer();
        Thread[] loss = new Thread[1];
        // The channel is lost while the delivery is checked: the loss runs on another thread from inside isOpen()
        Channel channel = (Channel) Proxy.newProxyInstance(Channel.class.getClassLoader(),
                new Class<?>[]{Channel.class}, (self, method, args) -> switch (method.getName()) {
                    case "isOpen" -> {
                        loss[0] = new Thread(observer::channelLost);
                        loss[0].start();
                        // Give the loss time to drain if it can get past the check: with the check outside the
                        // tracking lock it drains first and the delivery is tracked after it
                        loss[0].join(200);
                        yield true;
                    }
                    case "addShutdownListener" -> null;
                    case "hashCode" -> System.identityHashCode(self);
                    case "equals" -> self == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        observer.listen(null, channel);

        observer.received("orders", 10, 1, false, null);
        loss[0].join(5000);

        Assert.assertFalse(loss[0].isAlive(), "The channel loss did not finish.");
        Assert.assertEquals(observer.inflight(), 0, "A delivery checked while its channel was lost must be drained.");
    }

    @Test
    public void testTransactionalAckAllCoversOnlyEarlierDeliveries() {
        RabbitMQEventObserver observer = observer();
        observer.received("orders", 10, 1, false, null);
        observer.received("orders", 10, 2, false, null);
        RabbitMQEventTransaction transaction = new RabbitMQEventTransaction();
        transaction.settled(observer, 0, true, RabbitMQEventConstants.OUTCOME_ACCEPTED);
        // Arrives after the ack was sent, so the broker does not settle it with the commit
        observer.received("orders", 10, 3, false, null);

        transaction.end(true, false);
        Assert.assertEquals(observer.inflight(), 1);
        Assert.assertEquals(observer.destinationOf(3), "orders");
    }

    @Test
    public void testChannelShutdownDiscardsTheUncommittedTransaction() {
        FakeChannel channel = new FakeChannel();
        RabbitMQEventObserver observer = observer();
        observer.received("orders", 10, 1, false, null);
        RabbitMQEventTransaction transaction = new RabbitMQEventTransaction();
        transaction.discardOnShutdown(channel.proxy());
        transaction.settled(observer, 1, false, RabbitMQEventConstants.OUTCOME_ACCEPTED);
        transaction.published(observer, "events", 20);

        // The broker drops uncommitted acks and publishes with the channel
        channel.shutdown(false);
        Assert.assertEquals(transaction.pending(), 0);
        // A later commit on the recovered channel must not apply the dropped ack to a reused delivery tag
        transaction.end(true, false);
        Assert.assertEquals(observer.inflight(), 1);
        transaction.discardOnShutdown(null);
    }

    @Test
    public void testShutdownDuringCommitKeepsTheCommittedBatch() {
        FakeChannel channel = new FakeChannel();
        RabbitMQEventObserver observer = observer();
        observer.received("orders", 10, 1, false, null);
        RabbitMQEventTransaction transaction = new RabbitMQEventTransaction();
        transaction.discardOnShutdown(channel.proxy());
        transaction.settled(observer, 1, false, RabbitMQEventConstants.OUTCOME_ACCEPTED);
        transaction.published(observer, "events", 20);

        // txCommit succeeded, then the channel shut down before the metrics were counted
        transaction.ending();
        channel.shutdown(false);
        Assert.assertEquals(transaction.pending(), 2, "A batch being committed is left to the commit's outcome.");
        transaction.end(true, false);
        Assert.assertEquals(observer.inflight(), 0, "The committed ack must be counted.");
        Assert.assertEquals(transaction.pending(), 0);

        // After the commit ended, a shutdown discards again
        channel.recover();
        transaction.published(observer, "events", 20);
        channel.shutdown(false);
        Assert.assertEquals(transaction.pending(), 0);
    }

    @Test
    public void testRecordAfterShutdownIsDroppedUntilTheChannelRecovers() {
        FakeChannel channel = new FakeChannel();
        RabbitMQEventObserver observer = observer();
        RabbitMQEventTransaction transaction = new RabbitMQEventTransaction();
        transaction.discardOnShutdown(channel.proxy());
        channel.shutdown(false);

        // Read the transaction before the shutdown, recorded after the discard: the broker dropped this work
        transaction.published(observer, "events", 20);
        transaction.settled(observer, 1, false, RabbitMQEventConstants.OUTCOME_ACCEPTED);
        Assert.assertEquals(transaction.pending(), 0);

        channel.recover();
        transaction.published(observer, "events", 20);
        Assert.assertEquals(transaction.pending(), 1, "The recovered channel records again.");
    }

    @Test
    public void testPendingPublishDestinationsAreBounded() {
        RabbitMQEventObserver observer = observer();
        RabbitMQEventTransaction transaction = new RabbitMQEventTransaction();
        for (int i = 0; i <= LIMIT; i++) {
            transaction.published(observer, "exchange-" + i, 1);
        }
        // Past the limit a new destination is counted at once instead of kept
        Assert.assertEquals(transaction.pending(), LIMIT);
        // A destination already kept still aggregates
        transaction.published(observer, "exchange-0", 1);
        Assert.assertEquals(transaction.pending(), LIMIT);
    }

    @Test
    public void testTransactionalAckAllWithNothingOutstandingRecordsNothing() {
        RabbitMQEventObserver observer = observer();
        RabbitMQEventTransaction transaction = new RabbitMQEventTransaction();
        transaction.settled(observer, 0, true, RabbitMQEventConstants.OUTCOME_ACCEPTED);
        Assert.assertEquals(transaction.pending(), 0);
        Assert.assertEquals(observer.highestDeliveryTag(), -1);
    }

    @Test
    public void testDisabledObserverIgnoresEveryEvent() {
        RabbitMQEventObserver observer = new RabbitMQEventObserver(false, RabbitMQEventConstants.TYPE_CLIENT,
                "localhost", 5672);
        observer.published("events", true, 10);
        observer.internallyPublished("events", 10, System.nanoTime(), true, null);
        observer.bound("orders", null, null, 10);
        observer.settled(1, false, RabbitMQEventConstants.OUTCOME_ACCEPTED);
        observer.ackFailed(1, false);
        observer.linkState(true);
        observer.closed();
        observer.shareWith(null);
        Assert.assertEquals(observer.inflight(), 0);
        Assert.assertEquals(observer.linkState(), "NEW");
    }

    @Test
    public void testDisabledObserverAddsNoRuntimeTags() {
        // With metrics off and tracing on, the connector's spans must keep exactly the tags they had before
        RabbitMQEventObserver observer = new RabbitMQEventObserver(false, RabbitMQEventConstants.TYPE_LISTENER,
                "localhost", 5672);
        ObserverContext context = new ObserverContext();
        observer.tagRuntimeContext(context, "orders");
        observer.tagHandlerContext(context, "orders", "onMessage");
        Assert.assertTrue(tagsOf(context).isEmpty(), "A disabled observer must not tag the runtime's context.");
    }

    @Test
    public void testFailedReplyCountsAsFailedPublish() {
        RabbitMQEventObserver observer = observer();
        // Metrics are off in unit tests, so these only must not throw for either outcome
        observer.internallyPublished("", 10, System.nanoTime(), false, new IOException("broker gone"));
        observer.internallyPublished("", 0, System.nanoTime(), false, null);
        observer.internallyPublished("replies", 10, System.nanoTime(), true, null);
        observer.bound("orders", "onMessage", new IOException("bad payload"), 1_000);
        Assert.assertEquals(observer.inflight(), 0);
    }

    @Test
    public void testReplyOnATransactedChannelWaitsForTheCommit() {
        RabbitMQEventObserver observer = observer();
        RabbitMQEventTransaction transaction = new RabbitMQEventTransaction();
        observer.internallyPublished("replies", 10, System.nanoTime(), true, null, transaction);
        Assert.assertEquals(transaction.pending(), 1, "A reply the broker holds is counted at the commit.");
        // A failed reply never reached the broker, so it is counted at once
        observer.internallyPublished("replies", 0, System.nanoTime(), false, new IOException("gone"), transaction);
        Assert.assertEquals(transaction.pending(), 1);
        transaction.end(true, false);
        Assert.assertEquals(transaction.pending(), 0);
    }

    @Test
    public void testRuntimeContextGetsTheConnectorTags() {
        RabbitMQEventObserver observer = observer();
        ObserverContext context = new ObserverContext();
        observer.tagHandlerContext(context, "orders", "onRequest");
        Map<String, String> tags = tagsOf(context);
        Assert.assertEquals(tags.get("module"), "rabbitmq");
        Assert.assertEquals(tags.get("protocol"), "amqp");
        Assert.assertEquals(tags.get("type"), RabbitMQEventConstants.TYPE_LISTENER);
        Assert.assertEquals(tags.get("destination.template"), "orders");
        Assert.assertEquals(tags.get("handler.name"), "onRequest");

        ObserverContext noDestination = new ObserverContext();
        observer.tagHandlerContext(noDestination, null, null);
        Assert.assertEquals(tagsOf(noDestination).get("destination.template"), "none");
        Assert.assertEquals(tagsOf(noDestination).get("handler.name"), "none");

        // No context means no call to tag, and no context is created
        observer.tagHandlerContext(null, "orders", "onMessage");
        observer.tagRuntimeContext(null, "orders");
    }

    @Test
    public void testMetricContextUsesNoneForMissingValues() {
        Map<String, String> tags = tagsOf(new RabbitMQEventObserverContext(RabbitMQEventConstants.TYPE_CLIENT,
                null, null, "", null));
        Assert.assertEquals(tags.get("server.address"), "none");
        Assert.assertEquals(tags.get("server.port"), "none");
        Assert.assertEquals(tags.get("destination.template"), "none");
        Assert.assertEquals(tags.get("destination.kind"), "none");
    }

    @Test
    public void testMetricsAreNotReportedWhileDisabled() {
        RabbitMQEventObserverContext context = new RabbitMQEventObserverContext(RabbitMQEventConstants.TYPE_CLIENT,
                "localhost", "5672", "orders", RabbitMQEventConstants.DESTINATION_KIND_QUEUE);
        RabbitMQEventMetricsUtil.reportEventStage(context, "received", "success", "none", "none", 1);
        RabbitMQEventMetricsUtil.reportBytesTransferred(context, "inbound", 10);
        RabbitMQEventMetricsUtil.reportDatabindingDuration(context, "none", "none", 0.1);
        RabbitMQEventMetricsUtil.reportInternalOperationDuration(context, "publish", "none", 0.1);
        RabbitMQEventMetricsUtil.reportLinksActive(context, 1);
        RabbitMQEventMetricsUtil.reportInProgress(context, "inflight", 1);
        // Nothing was added to the context: every report returned before tagging it
        Assert.assertFalse(tagsOf(context).containsKey("event.stage"));
        Assert.assertFalse(tagsOf(context).containsKey("direction"));
        Assert.assertFalse(tagsOf(context).containsKey("link.kind"));
    }

    @Test
    public void testServerParsingEdgeCases() {
        Assert.assertEquals(RabbitMQEventObserver.parseServer("[fe80::1", 5672), new String[]{"fe80::1", "5672"});
        Assert.assertEquals(RabbitMQEventObserver.parseServer("amqp://user@/vhost", 5672),
                new String[]{"none", "none"});
        Assert.assertEquals(RabbitMQEventObserver.queueTemplate(null), "none");
    }

    private static Map<String, String> tagsOf(ObserverContext context) {
        Map<String, String> tags = new HashMap<>();
        context.getAllTags().forEach(tag -> tags.put(tag.getKey(), tag.getValue()));
        return tags;
    }

    /**
     * A connection that keeps the listeners the observer registers, so a test can fire them.
     */
    private static final class FakeConnection {
        private final List<ShutdownListener> shutdownListeners = new ArrayList<>();
        private final List<RecoveryListener> recoveryListeners = new ArrayList<>();
        private final Connection proxy = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class, Recoverable.class}, (self, method, args) -> switch (method.getName()) {
                    case "addShutdownListener" -> shutdownListeners.add((ShutdownListener) args[0]);
                    case "addRecoveryListener" -> recoveryListeners.add((RecoveryListener) args[0]);
                    case "hashCode" -> System.identityHashCode(self);
                    case "equals" -> self == args[0];
                    case "toString" -> "test connection";
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        Connection proxy() {
            return proxy;
        }

        void shutdown(boolean byApplication) {
            ShutdownSignalException cause = new ShutdownSignalException(true, byApplication, null, null);
            shutdownListeners.forEach(listener -> listener.shutdownCompleted(cause));
        }

        void recover() {
            recoveryListeners.forEach(listener -> {
                listener.handleRecoveryStarted((Recoverable) proxy);
                listener.handleRecovery((Recoverable) proxy);
            });
        }
    }

    /**
     * A channel that keeps the shutdown listener the observer registers.
     */
    private static final class FakeChannel {
        private final List<ShutdownListener> shutdownListeners = new ArrayList<>();
        private boolean open = true;
        private final Channel proxy = (Channel) Proxy.newProxyInstance(Channel.class.getClassLoader(),
                new Class<?>[]{Channel.class}, (self, method, args) -> switch (method.getName()) {
                    case "addShutdownListener" -> shutdownListeners.add((ShutdownListener) args[0]);
                    case "isOpen" -> open;
                    case "hashCode" -> System.identityHashCode(self);
                    case "equals" -> self == args[0];
                    case "toString" -> "test channel";
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        Channel proxy() {
            return proxy;
        }

        void shutdown(boolean byApplication) {
            open = false;
            ShutdownSignalException cause = new ShutdownSignalException(false, byApplication, null, null);
            shutdownListeners.forEach(listener -> listener.shutdownCompleted(cause));
        }

        void recover() {
            open = true;
        }
    }

    private static RabbitMQEventObserver observer() {
        return new RabbitMQEventObserver(true, RabbitMQEventConstants.TYPE_LISTENER, "localhost", 5672);
    }
}
