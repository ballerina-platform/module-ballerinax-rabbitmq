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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The publishes and settlements made in the current transaction of one channel. On a transacted channel the broker
 * applies them only when the transaction commits, so they are counted then: a commit counts them as they were
 * made, a failed commit counts the publishes failed and the messages released, and a rollback counts nothing. The
 * messages a rolled back transaction acknowledged stay unacknowledged on the channel, so they stay in flight. A
 * channel stays in transaction mode once selected, so this also holds operations made outside a Ballerina
 * transaction until the next commit, and the channel shutting down discards them.
 *
 * @since 3.8.0
 */
public final class RabbitMQEventTransaction {

    private static final Logger log = LoggerFactory.getLogger(RabbitMQEventTransaction.class);

    private record Publish(RabbitMQEventObserver observer, String exchange) {
    }

    private record Settlement(RabbitMQEventObserver observer, long deliveryTag, boolean multiple, String outcome) {
    }

    // Publish count and bytes per observer and exchange: bounded by the exchanges used, not the messages sent
    private final Map<Publish, long[]> publishes = new LinkedHashMap<>();
    private final List<Settlement> settlements = new ArrayList<>();

    /**
     * Records a message published in the transaction.
     */
    public synchronized void published(RabbitMQEventObserver observer, String exchange, long bytes) {
        try {
            long[] totals = publishes.computeIfAbsent(new Publish(observer, exchange), key -> new long[2]);
            totals[0]++;
            totals[1] += bytes;
        } catch (Throwable t) {
            log.debug("Failed to record a publish of a RabbitMQ transaction", t);
        }
    }

    /**
     * Records a basicAck or basicNack made in the transaction. Past the tracking limit a settlement is counted at
     * once rather than at the commit, so it is still counted exactly once, though a rollback cannot undo it.
     */
    public void settled(RabbitMQEventObserver observer, long deliveryTag, boolean multiple, String outcome) {
        boolean kept = false;
        try {
            long upTo = deliveryTag;
            if (multiple && deliveryTag == 0) {
                // The broker settles the deliveries outstanding when the ack arrives, not those received before the
                // commit, so the bound is fixed now
                upTo = observer.highestDeliveryTag();
                if (upTo < 0) {
                    return;
                }
            }
            synchronized (this) {
                if (settlements.size() < RabbitMQEventConstants.MAX_TRACKED_DELIVERIES) {
                    settlements.add(new Settlement(observer, upTo, multiple, outcome));
                    kept = true;
                }
            }
            if (!kept) {
                observer.settled(upTo, multiple, outcome);
            }
        } catch (Throwable t) {
            log.debug("Failed to record a settlement of a RabbitMQ transaction", t);
        }
    }

    /**
     * Counts the operations of the transaction that just ended and starts the next one.
     *
     * @param committed whether it was a commit, not a rollback
     * @param failed    whether the commit or rollback call failed
     */
    public void end(boolean committed, boolean failed) {
        Map<Publish, long[]> endedPublishes;
        List<Settlement> endedSettlements;
        synchronized (this) {
            endedPublishes = new LinkedHashMap<>(publishes);
            endedSettlements = new ArrayList<>(settlements);
            publishes.clear();
            settlements.clear();
        }
        if (!committed) {
            return;
        }
        try {
            for (Map.Entry<Publish, long[]> entry : endedPublishes.entrySet()) {
                Publish publish = entry.getKey();
                publish.observer().published(publish.exchange(), !failed, entry.getValue()[0],
                        entry.getValue()[1]);
            }
            for (Settlement settlement : endedSettlements) {
                if (failed) {
                    settlement.observer().commitFailed(settlement.deliveryTag(), settlement.multiple());
                } else {
                    settlement.observer().settled(settlement.deliveryTag(), settlement.multiple(),
                            settlement.outcome());
                }
            }
        } catch (Throwable t) {
            log.debug("Failed to record the end of a RabbitMQ transaction", t);
        }
    }

    /**
     * Discards the current transaction's operations whenever the channel shuts down, as the broker does.
     */
    public void discardOnShutdown(Channel channel) {
        try {
            if (channel != null) {
                channel.addShutdownListener(cause -> discard());
            }
        } catch (Throwable t) {
            log.debug("Failed to follow the shutdown of a RabbitMQ transacted channel", t);
        }
    }

    /**
     * Drops the operations of the current transaction without counting them: the broker discards a channel's
     * uncommitted publishes and acks when the channel shuts down. The acknowledged messages are released with the
     * channel, and the delivery tags of a recovered channel restart, so an old settlement must not apply to them.
     */
    public synchronized void discard() {
        publishes.clear();
        settlements.clear();
    }

    synchronized int pending() {
        return publishes.size() + settlements.size();
    }
}
