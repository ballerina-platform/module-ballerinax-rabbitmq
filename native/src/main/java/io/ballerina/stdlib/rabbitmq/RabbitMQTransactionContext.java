/*
 * Copyright (c) 2019, WSO2 Inc. (http://www.wso2.org) All Rights Reserved.
 *
 * WSO2 Inc. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package io.ballerina.stdlib.rabbitmq;

import com.rabbitmq.client.Channel;
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.transactions.BallerinaTransactionContext;
import io.ballerina.runtime.transactions.TransactionLocalContext;
import io.ballerina.runtime.transactions.TransactionResourceManager;
import io.ballerina.stdlib.rabbitmq.observability.RabbitMQEventTransaction;
import io.ballerina.stdlib.rabbitmq.observability.RabbitMQSpanLink;
import io.ballerina.stdlib.rabbitmq.observability.RabbitMQTransactionTrace;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

import javax.transaction.xa.XAResource;

/**
 * Channel wrapper class to handle Ballerina transaction logic.
 *
 * @since 0.995
 */
public class RabbitMQTransactionContext implements BallerinaTransactionContext {
    private final Channel channel;
    private final String connectorId;
    private final RabbitMQTransactionTrace trace;
    private final RabbitMQEventTransaction events = new RabbitMQEventTransaction();
    // Set once txSelect succeeded. AMQP 0-9-1 cannot take a channel out of transaction mode: after a commit or
    // rollback the next transaction starts at once, so every later publish and ack waits for a commit.
    private volatile boolean transactional = false;

    /**
     * Initializes the rabbitmq transaction context.
     *
     * @param channel     RabbitMQ Channel.
     * @param connectorId Connector ID.
     * @param type        Client or listener.
     */
    public RabbitMQTransactionContext(Channel channel, String connectorId, String type) {
        this.channel = channel;
        this.connectorId = connectorId;
        this.trace = new RabbitMQTransactionTrace(type);
        if (ObserveUtils.isMetricsEnabled()) {
            events.discardOnShutdown(channel);
        }
    }

    @Override
    public void commit() {
        end(true);
    }

    @Override
    public void rollback() {
        end(false);
    }

    private void end(boolean commit) {
        boolean failed = true;
        events.ending();
        try {
            if (commit) {
                channel.txCommit();
            } else {
                channel.txRollback();
            }
            failed = false;
        } catch (IOException exception) {
            String message = commit ? RabbitMQConstants.COMMIT_FAILED : RabbitMQConstants.ROLLBACK_FAILED;
            throw RabbitMQUtils.returnErrorValue(message + exception.getMessage());
        } finally {
            trace.finish(channel, commit, failed);
            events.end(commit, failed);
        }
    }

    RabbitMQEventTransaction events() {
        return events;
    }

    /**
     * Whether the channel is in the broker's transaction mode, so a publish or ack sent now takes effect only at the
     * next commit, in this Ballerina transaction or a later one.
     */
    boolean isTransactional() {
        return transactional;
    }

    @Override
    public void close() {
        // Do nothing
    }

    @Override
    public XAResource getXAResource() {
        // Not supported
        return null;
    }

    void addSpanLinks(Environment environment, List<RabbitMQSpanLink> links) {
        trace.record(environment, links);
    }

    /**
     * Handles the transaction block if the context is in transaction.
     */
    void handleTransactionBlock() {
        TransactionResourceManager trxResourceManager = TransactionResourceManager.getInstance();
        TransactionLocalContext transactionLocalContext = trxResourceManager.getCurrentTransactionContext();
        BallerinaTransactionContext txContext = transactionLocalContext.getTransactionContext(connectorId);
        if (Objects.isNull(txContext)) {
            try {
                channel.txSelect();
                transactional = true;
            } catch (IOException exception) {
                throw RabbitMQUtils.returnErrorValue("I/O Error occurred while initiating the transaction."
                        + exception.getMessage());
            }
            transactionLocalContext.registerTransactionContext(connectorId, this);
            String globalTxId = transactionLocalContext.getGlobalTransactionId();
            String currentTxBlockId = transactionLocalContext.getCurrentTransactionBlockId();
            TransactionResourceManager.getInstance().register(globalTxId, currentTxBlockId, this);
        }
    }
}
