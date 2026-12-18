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
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.utils.TypeUtils;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.ObserverContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;

import static io.ballerina.stdlib.rabbitmq.observability.RabbitMQEventConstants.NONE;

/**
 * Records the {@code event_*} metrics of one RabbitMQ client or listener. One instance belongs to the Ballerina
 * object that owns the channel; the Caller of a listener handler shares the listener's.
 *
 * @since 3.8.0
 */
public final class RabbitMQEventObserver {

    private static final Logger log = LoggerFactory.getLogger(RabbitMQEventObserver.class);
    private static final String NATIVE_DATA_KEY = "RabbitMQEventObserver";
    private static final RabbitMQEventObserver DISABLED = new RabbitMQEventObserver(false,
            RabbitMQEventConstants.TYPE_CLIENT, null, 0);

    private enum LinkState { NEW, UP, DOWN, CLOSED }

    /**
     * A delivery handed to the application and not settled yet.
     *
     * @param destination the queue template it came from, or {@code none} when it was not tracked
     * @param handler     the service method it went to, or {@code none} for a client receive
     */
    record Delivery(String destination, String handler) {
    }

    private static final Delivery UNTRACKED = new Delivery(NONE, NONE);

    private final boolean enabled;
    private final String type;
    private final String serverAddress;
    private final String serverPort;

    private LinkState linkState = LinkState.NEW;

    // Unsettled deliveries of the channel by delivery tag, guarded by trackingLock with the fields below
    private final NavigableMap<Long, Delivery> unsettled = new ConcurrentSkipListMap<>();
    private final Object trackingLock = new Object();
    // Deliveries past the tracking limit: their settlement is still counted, without a destination
    private long untracked = 0;
    private long maxUntrackedTag = -1;
    // The highest delivery tag handed out on the channel, tracked or not, so an ack of every delivery can be bounded
    private long highestTag = -1;
    // The channel the deliveries come from, so a delivery handled after the channel is lost is not tracked
    private volatile Channel channel;
    // Set by close or stop, after which nothing is counted settled again
    private boolean closed = false;

    RabbitMQEventObserver(boolean enabled, String type, String host, long port) {
        this.enabled = enabled;
        this.type = type;
        String[] server = parseServer(host, port);
        this.serverAddress = server[0];
        this.serverPort = server[1];
    }

    /**
     * Creates the observer of a client or listener and attaches it to the Ballerina object. The connection was
     * just opened, so the link starts up; its later state comes from the client library's shutdown and recovery
     * events.
     */
    public static void attach(BObject object, String type, String host, long port, Connection connection,
                              Channel channel) {
        try {
            RabbitMQEventObserver observer = new RabbitMQEventObserver(ObserveUtils.isMetricsEnabled(), type, host,
                    port);
            object.addNativeData(NATIVE_DATA_KEY, observer);
            if (!observer.enabled) {
                return;
            }
            observer.registerLink();
            observer.linkState(true);
            observer.listen(connection, channel);
        } catch (Throwable t) {
            log.debug("Failed to attach the RabbitMQ event observer", t);
        }
    }

    /**
     * Returns the observer attached to a Ballerina object, or one that records nothing.
     */
    public static RabbitMQEventObserver of(BObject object) {
        Object observer = object == null ? null : object.getNativeData(NATIVE_DATA_KEY);
        return observer instanceof RabbitMQEventObserver rabbitMQEventObserver ? rabbitMQEventObserver : DISABLED;
    }

    /**
     * Attaches this observer to another Ballerina object, such as the Caller of a listener handler.
     */
    public void shareWith(BObject object) {
        // Also when disabled, so the Caller keeps the listener's identity instead of the shared client default
        if (object != null) {
            object.addNativeData(NATIVE_DATA_KEY, this);
        }
    }

    void listen(Connection connection, Channel channel) {
        if (connection != null) {
            connection.addShutdownListener(cause -> {
                if (!cause.isInitiatedByApplication()) {
                    linkState(false);
                }
            });
            if (connection instanceof Recoverable recoverable) {
                recoverable.addRecoveryListener(new RecoveryListener() {
                    @Override
                    public void handleRecovery(Recoverable recovered) {
                        linkState(true);
                    }

                    @Override
                    public void handleRecoveryStarted(Recoverable recovering) {
                        // The link went down when the connection shut down
                    }
                });
            }
        }
        if (channel != null) {
            this.channel = channel;
            // The broker requeues the unacknowledged messages of a channel that shuts down
            channel.addShutdownListener(cause -> {
                if (!cause.isInitiatedByApplication()) {
                    channelLost();
                }
            });
        }
    }

    String getType() {
        return type;
    }

    String getServerAddress() {
        return serverAddress;
    }

    String getServerPort() {
        return serverPort;
    }

    /**
     * Records messages published to an exchange, or a publish that failed.
     *
     * @param exchange the exchange name; empty for the default exchange
     */
    public void published(String exchange, boolean success, long bytes) {
        published(exchange, success, 1, bytes);
    }

    /**
     * Records several messages published to one exchange, such as those of a committed transaction.
     */
    void published(String exchange, boolean success, long count, long bytes) {
        if (!enabled) {
            return;
        }
        try {
            String destination = exchangeTemplate(exchange);
            RabbitMQEventMetricsUtil.reportEventStage(
                    eventContext(destination, RabbitMQEventConstants.DESTINATION_KIND_EXCHANGE),
                    RabbitMQEventConstants.STAGE_PUBLISHED,
                    success ? RabbitMQEventConstants.OUTCOME_SUCCESS : RabbitMQEventConstants.OUTCOME_FAILURE,
                    NONE, NONE, count);
            if (success) {
                RabbitMQEventMetricsUtil.reportBytesTransferred(
                        destinationContext(destination, RabbitMQEventConstants.DESTINATION_KIND_EXCHANGE),
                        RabbitMQEventConstants.DIRECTION_OUTBOUND, bytes);
            }
        } catch (Throwable t) {
            log.debug("Failed to record a RabbitMQ publish", t);
        }
    }

    /**
     * Records a publish the connector makes on its own, such as the reply to an {@code onRequest} handler.
     */
    public void internallyPublished(String exchange, long bytes, long startNanos, boolean success, Throwable error) {
        internallyPublished(exchange, bytes, startNanos, success, error, null);
    }

    /**
     * Records a publish the connector makes on its own on a channel that may be in transaction mode. The call is
     * timed at once; a successful publish on a transacted channel is counted when the transaction commits.
     *
     * @param transaction the channel's broker transaction when the publish was sent, or {@code null}
     */
    public void internallyPublished(String exchange, long bytes, long startNanos, boolean success, Throwable error,
                                    RabbitMQEventTransaction transaction) {
        if (!enabled) {
            return;
        }
        try {
            String errorType = success ? NONE
                    : error != null ? errorType(error) : RabbitMQEventConstants.OTHER_ERROR;
            RabbitMQEventMetricsUtil.reportInternalOperationDuration(
                    destinationContext(exchangeTemplate(exchange), RabbitMQEventConstants.DESTINATION_KIND_EXCHANGE),
                    RabbitMQEventConstants.OPERATION_PUBLISH, errorType, seconds(startNanos));
        } catch (Throwable t) {
            log.debug("Failed to record a RabbitMQ reply", t);
        }
        if (success && transaction != null) {
            transaction.published(this, exchange, bytes);
        } else {
            published(exchange, success, bytes);
        }
    }

    /**
     * Records one message arriving from a queue. With automatic acknowledgement the broker settles it on delivery;
     * otherwise it stays in flight until it is acknowledged, rejected or its channel goes away.
     *
     * @param handler the service method it is dispatched to, or {@code null} for a client receive
     */
    public void received(String queue, long bytes, long deliveryTag, boolean autoAck, String handler) {
        if (!enabled) {
            return;
        }
        try {
            String destination = queueTemplate(queue);
            String handlerName = handler == null ? NONE : handler;
            RabbitMQEventMetricsUtil.reportEventStage(
                    eventContext(destination, RabbitMQEventConstants.DESTINATION_KIND_QUEUE),
                    RabbitMQEventConstants.STAGE_RECEIVED, RabbitMQEventConstants.OUTCOME_SUCCESS, NONE, NONE, 1);
            RabbitMQEventMetricsUtil.reportBytesTransferred(
                    destinationContext(destination, RabbitMQEventConstants.DESTINATION_KIND_QUEUE),
                    RabbitMQEventConstants.DIRECTION_INBOUND, bytes);
            if (autoAck) {
                RabbitMQEventMetricsUtil.reportEventStage(
                        eventContext(destination, RabbitMQEventConstants.DESTINATION_KIND_QUEUE),
                        RabbitMQEventConstants.STAGE_SETTLED, RabbitMQEventConstants.OUTCOME_ACCEPTED, NONE,
                        handlerName, 1);
                return;
            }
            track(deliveryTag, new Delivery(destination, handlerName));
        } catch (Throwable t) {
            log.debug("Failed to record a RabbitMQ delivery", t);
        }
    }

    void track(long deliveryTag, Delivery delivery) {
        boolean tracked;
        synchronized (trackingLock) {
            // A delivery the client still dispatches after its channel was lost is already back in the queue. Checked
            // under the lock that channelLost() drains with: the client marks the channel closed before it calls the
            // shutdown listener, so a delivery is either seen as lost here or drained there, never left behind.
            Channel deliveryChannel = channel;
            if (closed || (deliveryChannel != null && !deliveryChannel.isOpen())) {
                return;
            }
            highestTag = Math.max(highestTag, deliveryTag);
            if (unsettled.size() >= RabbitMQEventConstants.MAX_TRACKED_DELIVERIES
                    && !unsettled.containsKey(deliveryTag)) {
                untracked++;
                maxUntrackedTag = Math.max(maxUntrackedTag, deliveryTag);
                return;
            }
            tracked = unsettled.put(deliveryTag, delivery) == null;
        }
        if (tracked) {
            reportInflight(delivery, 1);
        }
    }

    /**
     * Records the time taken to bind a received payload to the type the application asked for. A payload that
     * cannot be bound or fails its constraints never reaches the handler or the caller as a message, so it is also
     * counted as a second received event, {@code skipped} with {@code validation_failed}. The connector does not
     * settle it: with manual acknowledgement it stays in flight, as the broker still holds it unacknowledged.
     *
     * @param handler      the service method it is bound for, or {@code null} for a client receive
     * @param elapsedNanos the time binding took, in nanoseconds
     */
    public void bound(String queue, String handler, Throwable error, long elapsedNanos) {
        if (!enabled) {
            return;
        }
        try {
            String destination = queueTemplate(queue);
            String handlerName = handler == null ? NONE : handler;
            RabbitMQEventMetricsUtil.reportDatabindingDuration(
                    destinationContext(destination, RabbitMQEventConstants.DESTINATION_KIND_QUEUE),
                    handlerName, errorType(error), elapsedNanos / 1_000_000_000.0);
            if (error != null) {
                RabbitMQEventMetricsUtil.reportEventStage(
                        eventContext(destination, RabbitMQEventConstants.DESTINATION_KIND_QUEUE),
                        RabbitMQEventConstants.STAGE_RECEIVED, RabbitMQEventConstants.OUTCOME_SKIPPED,
                        RabbitMQEventConstants.REASON_VALIDATION_FAILED, handlerName, 1);
            }
        } catch (Throwable t) {
            log.debug("Failed to record a RabbitMQ data binding", t);
        }
    }

    /**
     * Records a successful basicAck or basicNack. A multiple settlement covers every unsettled delivery up to its
     * tag, and every one with tag 0.
     */
    public void settled(long deliveryTag, boolean multiple, String outcome) {
        if (!enabled) {
            return;
        }
        try {
            report(take(deliveryTag, multiple, true), outcome, NONE);
        } catch (Throwable t) {
            log.debug("Failed to record a RabbitMQ settlement", t);
        }
    }

    /**
     * Records a basicAck or basicNack that failed, or a settlement whose transaction failed to commit. The messages
     * stay with the broker, which delivers them again, so they count as released.
     */
    public void settlementFailed(long deliveryTag, boolean multiple, String reason) {
        if (!enabled) {
            return;
        }
        try {
            report(take(deliveryTag, multiple, false), RabbitMQEventConstants.OUTCOME_RELEASED, reason);
        } catch (Throwable t) {
            log.debug("Failed to record a failed RabbitMQ settlement", t);
        }
    }

    /**
     * Records a settlement call that failed. Exposed for the client and Caller acknowledgements.
     */
    public void ackFailed(long deliveryTag, boolean multiple) {
        settlementFailed(deliveryTag, multiple, RabbitMQEventConstants.REASON_ACK_FAILED);
    }

    /**
     * Records a settlement whose transaction failed to commit.
     */
    void commitFailed(long deliveryTag, boolean multiple) {
        settlementFailed(deliveryTag, multiple, RabbitMQEventConstants.REASON_COMMIT_FAILED);
    }

    /**
     * Returns the queue template of an unsettled delivery, or {@code none}, to tag the runtime's call that settles it.
     */
    public String destinationOf(long deliveryTag) {
        Delivery delivery = unsettled.get(deliveryTag);
        return delivery == null ? NONE : delivery.destination();
    }

    // Removes the deliveries a settlement covers. A delivery past the tracking limit is counted only when the
    // settlement succeeded: a failed one may be a tag the broker never knew.
    private Map<Delivery, Integer> take(long deliveryTag, boolean multiple, boolean success) {
        Map<Delivery, Integer> taken = new HashMap<>();
        synchronized (trackingLock) {
            if (closed) {
                return taken;
            }
            if (!multiple) {
                Delivery delivery = unsettled.remove(deliveryTag);
                if (delivery != null) {
                    taken.merge(delivery, 1, Integer::sum);
                } else if (success && untracked > 0) {
                    untracked--;
                    taken.merge(UNTRACKED, 1, Integer::sum);
                }
                return taken;
            }
            Iterator<Map.Entry<Long, Delivery>> entries = (deliveryTag == 0 ? unsettled
                    : unsettled.headMap(deliveryTag, true)).entrySet().iterator();
            while (entries.hasNext()) {
                taken.merge(entries.next().getValue(), 1, Integer::sum);
                entries.remove();
            }
            if (success && untracked > 0 && (deliveryTag == 0 || deliveryTag >= maxUntrackedTag)) {
                taken.merge(UNTRACKED, (int) untracked, Integer::sum);
                untracked = 0;
                maxUntrackedTag = -1;
            }
        }
        return taken;
    }

    private void report(Map<Delivery, Integer> taken, String outcome, String reason) {
        for (Map.Entry<Delivery, Integer> entry : taken.entrySet()) {
            Delivery delivery = entry.getKey();
            int count = entry.getValue();
            RabbitMQEventMetricsUtil.reportEventStage(eventContext(delivery.destination(),
                            delivery == UNTRACKED ? NONE : RabbitMQEventConstants.DESTINATION_KIND_QUEUE),
                    RabbitMQEventConstants.STAGE_SETTLED, outcome, reason, delivery.handler(), count);
            if (delivery != UNTRACKED) {
                reportInflight(delivery, -count);
            }
        }
    }

    /**
     * Records the channel shutting down without the application asking, such as on a connection loss or a channel
     * error. The broker requeues its unacknowledged messages; delivery tags restart on a recovered channel.
     */
    void channelLost() {
        try {
            report(drain(false), RabbitMQEventConstants.OUTCOME_RELEASED, NONE);
        } catch (Throwable t) {
            log.debug("Failed to record a lost RabbitMQ channel", t);
        }
    }

    /**
     * Records the client or listener being closed. Unsettled messages go back to the broker, and nothing settled
     * later is counted again.
     */
    public void closed() {
        if (!enabled) {
            return;
        }
        try {
            report(drain(true), RabbitMQEventConstants.OUTCOME_RELEASED, NONE);
        } catch (Throwable t) {
            log.debug("Failed to record a closed RabbitMQ channel", t);
        }
        linkClosed();
    }

    private Map<Delivery, Integer> drain(boolean close) {
        Map<Delivery, Integer> drained = new HashMap<>();
        synchronized (trackingLock) {
            if (closed) {
                return drained;
            }
            closed = close;
            for (Delivery delivery : unsettled.values()) {
                drained.merge(delivery, 1, Integer::sum);
            }
            unsettled.clear();
            if (untracked > 0) {
                drained.merge(UNTRACKED, (int) untracked, Integer::sum);
            }
            untracked = 0;
            maxUntrackedTag = -1;
            // A recovered channel restarts its delivery tags
            highestTag = -1;
        }
        return drained;
    }

    /**
     * Returns the highest delivery tag handed out with manual acknowledgement and not drained since, or -1. An ack
     * of every delivery (tag 0 with multiple) covers the deliveries up to it at the time the ack is sent.
     */
    long highestDeliveryTag() {
        synchronized (trackingLock) {
            return highestTag;
        }
    }

    int inflight() {
        return unsettled.size();
    }

    synchronized String linkState() {
        return linkState.name();
    }

    long untracked() {
        synchronized (trackingLock) {
            return untracked;
        }
    }

    // A delta, not a value: several clients on one queue share the series
    private void reportInflight(Delivery delivery, int delta) {
        if (delta == 0) {
            return;
        }
        RabbitMQEventObserverContext observerContext = destinationContext(delivery.destination(),
                RabbitMQEventConstants.DESTINATION_KIND_QUEUE);
        observerContext.addTag(RabbitMQEventConstants.TAG_CONSUMER_GROUP, NONE);
        observerContext.addTag(RabbitMQEventConstants.TAG_DESTINATION_PARTITION, NONE);
        RabbitMQEventMetricsUtil.reportInProgress(observerContext, RabbitMQEventConstants.INPROGRESS_INFLIGHT, delta);
    }

    synchronized void linkState(boolean up) {
        if (!enabled || linkState == LinkState.CLOSED) {
            return;
        }
        try {
            if (up && linkState != LinkState.UP) {
                RabbitMQEventMetricsUtil.reportLinksActive(context(), 1);
                linkState = LinkState.UP;
            } else if (!up && linkState == LinkState.UP) {
                RabbitMQEventMetricsUtil.reportLinksActive(context(), -1);
                linkState = LinkState.DOWN;
            }
        } catch (Throwable t) {
            log.debug("Failed to record the RabbitMQ link state", t);
        }
    }

    private synchronized void linkClosed() {
        if (!enabled || linkState == LinkState.CLOSED) {
            return;
        }
        try {
            if (linkState == LinkState.UP) {
                RabbitMQEventMetricsUtil.reportLinksActive(context(), -1);
            }
        } catch (Throwable t) {
            log.debug("Failed to record the RabbitMQ link closing", t);
        }
        linkState = LinkState.CLOSED;
    }

    private void registerLink() {
        RabbitMQEventMetricsUtil.reportLinksActive(context(), 0);
    }

    private RabbitMQEventObserverContext context() {
        return new RabbitMQEventObserverContext(type, serverAddress, serverPort);
    }

    private RabbitMQEventObserverContext destinationContext(String destination, String destinationKind) {
        return new RabbitMQEventObserverContext(type, serverAddress, serverPort, destination, destinationKind);
    }

    // RabbitMQ has no consumer groups or partitions
    private RabbitMQEventObserverContext eventContext(String destination, String destinationKind) {
        RabbitMQEventObserverContext observerContext = destinationContext(destination, destinationKind);
        observerContext.addTag(RabbitMQEventConstants.TAG_CONSUMER_GROUP, NONE);
        observerContext.addTag(RabbitMQEventConstants.TAG_DESTINATION_PARTITION, NONE);
        return observerContext;
    }

    /**
     * Adds the standard tags to the runtime's observer context of a handler run or client call, so the runtime's
     * own metrics can be filtered like the {@code event_*} metrics.
     */
    public void tagRuntimeContext(ObserverContext context, String destination) {
        // The tags let the runtime's metrics be filtered like event_*; with metrics off they would only add span
        // tags the connector did not set before
        if (!enabled || context == null) {
            return;
        }
        try {
            context.addTag(RabbitMQEventConstants.TAG_MODULE, RabbitMQEventConstants.MODULE_RABBITMQ);
            context.addTag(RabbitMQEventConstants.TAG_PROTOCOL, RabbitMQEventConstants.PROTOCOL_AMQP);
            context.addTag(RabbitMQEventConstants.TAG_TYPE, type);
            context.addTag(RabbitMQEventConstants.TAG_DESTINATION_TEMPLATE,
                    destination == null || destination.isEmpty() ? NONE : destination);
            String instanceUrl = RabbitMQEventMetricsUtil.getInstanceUrl();
            if (instanceUrl != null) {
                context.addTag(RabbitMQEventConstants.TAG_INSTANCE_URL, instanceUrl);
            }
        } catch (Throwable t) {
            log.debug("Failed to tag a RabbitMQ runtime observer context", t);
        }
    }

    /**
     * Tags the observer context a listener hands to the runtime for one handler call.
     */
    public void tagHandlerContext(ObserverContext context, String destination, String handler) {
        if (!enabled || context == null) {
            return;
        }
        tagRuntimeContext(context, destination);
        try {
            context.addTag(RabbitMQEventConstants.TAG_HANDLER_NAME, handler == null ? NONE : handler);
        } catch (Throwable t) {
            log.debug("Failed to tag a RabbitMQ handler observer context", t);
        }
    }

    /**
     * Tags the observer context of the client or Caller call running now. A context is never created here: one
     * without a span would become the parent of the next traced call on the strand.
     *
     * @param destination the destination template of the call, or {@code null} when it has none
     */
    public void tagRuntimeCall(Environment env, String destination) {
        if (!enabled || !ObserveUtils.isObservabilityEnabled()) {
            return;
        }
        try {
            tagRuntimeContext(ObserveUtils.getObserverContextOfCurrentFrame(env), destination);
        } catch (Throwable t) {
            log.debug("Failed to tag a RabbitMQ client call", t);
        }
    }

    static double seconds(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000_000.0;
    }

    static String errorType(Throwable error) {
        if (error == null) {
            return NONE;
        }
        if (error instanceof BError bError) {
            String name = TypeUtils.getType(bError).getName();
            return name == null || name.isEmpty() ? RabbitMQEventConstants.OTHER_ERROR : name;
        }
        String name = error.getClass().getSimpleName();
        return name.isEmpty() ? RabbitMQEventConstants.OTHER_ERROR : name;
    }

    /**
     * Returns the destination template of a queue: server-named queues share one series.
     */
    public static String queueTemplate(String queue) {
        return queue == null || queue.isEmpty() ? NONE : RabbitMQObservabilityUtil.queueTemplate(queue);
    }

    /**
     * Returns the destination template of an exchange: the default exchange is {@code amq.default}.
     */
    public static String exchangeTemplate(String exchange) {
        return RabbitMQObservabilityUtil.exchangeTemplate(exchange);
    }

    /**
     * Returns the lower-cased host and the port the client connects to first. A scheme, user information and IPv6
     * brackets are removed, so no credential reaches a tag.
     */
    static String[] parseServer(String host, long port) {
        String portValue = port > 0 ? String.valueOf(port) : RabbitMQEventConstants.DEFAULT_PORT;
        if (host == null || host.isBlank()) {
            return new String[]{NONE, NONE};
        }
        String address = host.trim();
        int scheme = address.indexOf("://");
        if (scheme >= 0) {
            address = address.substring(scheme + 3);
        }
        int userInfo = address.lastIndexOf('@');
        if (userInfo >= 0) {
            address = address.substring(userInfo + 1);
        }
        int slash = address.indexOf('/');
        if (slash >= 0) {
            address = address.substring(0, slash);
        }
        if (address.startsWith("[")) {
            int end = address.indexOf(']');
            address = end > 0 ? address.substring(1, end) : address.substring(1);
        } else if (address.indexOf(':') >= 0 && address.indexOf(':') == address.lastIndexOf(':')) {
            // host:port; a bare IPv6 address has several colons and no port
            address = address.substring(0, address.indexOf(':'));
        }
        return address.isEmpty() ? new String[]{NONE, NONE}
                : new String[]{address.toLowerCase(Locale.ROOT), portValue};
    }
}
