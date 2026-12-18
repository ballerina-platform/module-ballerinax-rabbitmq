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

package io.ballerina.stdlib.rabbitmq.util;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.ShutdownSignalException;
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.types.ObjectType;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.utils.TypeUtils;
import io.ballerina.runtime.api.values.BArray;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.api.values.BTypedesc;
import io.ballerina.stdlib.rabbitmq.RabbitMQConstants;
import io.ballerina.stdlib.rabbitmq.RabbitMQTransactionContext;
import io.ballerina.stdlib.rabbitmq.RabbitMQUtils;
import io.ballerina.stdlib.rabbitmq.observability.RabbitMQEventConstants;
import io.ballerina.stdlib.rabbitmq.observability.RabbitMQEventObserver;
import io.ballerina.stdlib.rabbitmq.observability.RabbitMQEventTransaction;
import io.ballerina.stdlib.rabbitmq.observability.RabbitMQMetricsUtil;
import io.ballerina.stdlib.rabbitmq.observability.RabbitMQObservabilityConstants;
import io.ballerina.stdlib.rabbitmq.observability.RabbitMQTracingUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

import static io.ballerina.runtime.api.constants.RuntimeConstants.ORG_NAME_SEPARATOR;
import static io.ballerina.runtime.api.constants.RuntimeConstants.VERSION_SEPARATOR;
import static io.ballerina.stdlib.rabbitmq.RabbitMQConstants.CONSTRAINT_VALIDATION;
import static io.ballerina.stdlib.rabbitmq.RabbitMQUtils.createAndPopulateMessageRecord;
import static io.ballerina.stdlib.rabbitmq.RabbitMQUtils.createPayload;
import static io.ballerina.stdlib.rabbitmq.RabbitMQUtils.getElementTypeDescFromArrayTypeDesc;
import static io.ballerina.stdlib.rabbitmq.RabbitMQUtils.getRecordType;
import static io.ballerina.stdlib.rabbitmq.RabbitMQUtils.validateConstraints;

/**
 * Util class for RabbitMQ Channel handling.
 *
 * @since 0.995.0
 */
public class ChannelUtils {
    // Observability never fails a messaging call: what it throws is logged here
    private static final Logger LOG = LoggerFactory.getLogger(ChannelUtils.class);

    public static Object createChannel(BString host, long port, BObject channelObj,
                                       BMap<BString, Object> connectionConfig) {
        Object result = ConnectionUtils.createConnection(host, port, connectionConfig);
        if (result instanceof Connection) {
            Connection connection = (Connection) result;
            try {
                Channel channel = connection.createChannel();
                RabbitMQMetricsUtil.reportNewChannel(channel);
                String connectorId = channelObj.getStringValue(RabbitMQConstants.CONNECTOR_ID).getValue();
                channelObj.addNativeData(RabbitMQConstants.CHANNEL_NATIVE_OBJECT, channel);
                channelObj.addNativeData(CONSTRAINT_VALIDATION,
                        connectionConfig.getBooleanValue(StringUtils.fromString(CONSTRAINT_VALIDATION)));
                channelObj.addNativeData(RabbitMQConstants.RABBITMQ_TRANSACTION_CONTEXT,
                        new RabbitMQTransactionContext(channel, connectorId,
                                RabbitMQObservabilityConstants.TYPE_CLIENT));
                RabbitMQEventObserver.attach(channelObj, RabbitMQEventConstants.TYPE_CLIENT, host.getValue(), port,
                        connection, channel);
                return null;
            } catch (IOException exception) {
                RabbitMQMetricsUtil.reportError(connection, RabbitMQObservabilityConstants.ERROR_TYPE_CHANNEL_CREATE);
                return RabbitMQUtils.returnErrorValue("Error occurred while initializing the channel: "
                        + exception.getMessage());
            }
        }
        return result;
    }

    public static Object queueDeclare(Environment environment, BObject clientObj,
                                      BString queueName, Object queueConfig) {
        boolean durable = true;
        boolean exclusive = false;
        boolean autoDelete = false;
        Map<String, Object> argumentsMap = new HashMap<>();
        Channel channel = (Channel) clientObj.getNativeData(RabbitMQConstants.CHANNEL_NATIVE_OBJECT);
        RabbitMQEventObserver.of(clientObj).tagRuntimeCall(environment,
                RabbitMQEventObserver.queueTemplate(queueName.getValue()));
        try {
            if (queueConfig != null) {
                @SuppressWarnings(RabbitMQConstants.UNCHECKED)
                BMap<BString, Object> config = (BMap<BString, Object>) queueConfig;
                durable = config.getBooleanValue(RabbitMQConstants.QUEUE_DURABLE);
                exclusive = config.getBooleanValue(RabbitMQConstants.QUEUE_EXCLUSIVE);
                autoDelete = config.getBooleanValue(RabbitMQConstants.QUEUE_AUTO_DELETE);
                if (config.getMapValue(RabbitMQConstants.QUEUE_ARGUMENTS) != null) {
                    @SuppressWarnings(RabbitMQConstants.UNCHECKED)
                    HashMap<BString, Object> queueArgs =
                            (HashMap<BString, Object>) config.getMapValue(RabbitMQConstants.QUEUE_ARGUMENTS);
                    queueArgs.forEach((k, v) -> argumentsMap.put(k.getValue(), getConvertedValue(v)));
                }
            }
            channel.queueDeclare(queueName.getValue(), durable, exclusive, autoDelete, argumentsMap);
            RabbitMQMetricsUtil.reportNewQueue(channel, queueName.getValue());
            RabbitMQTracingUtil.traceQueueResourceInvocation(channel, queueName.getValue(), environment);
        } catch (IOException | ShutdownSignalException exception) {
            RabbitMQMetricsUtil.reportError(channel, RabbitMQObservabilityConstants.ERROR_TYPE_QUEUE_DECLARE);
            return RabbitMQUtils.returnErrorValue("Error occurred while declaring the queue: "
                                                          + exception.getMessage());
        } catch (BError error) {
            return RabbitMQUtils.returnErrorValueWithCause("Error occurred while declaring the queue: "
                    + error.getMessage(), error);
        }
        return null;
    }

    public static Object getConvertedValue(Object v) {
        if (v instanceof BString) {
            return ((BString) v).getValue();
        } else if (v instanceof Float) {
            return v;
        } else if (v instanceof Long) {
            return ((Long) v).intValue();
        } else if (v instanceof Boolean) {
            return v;
        } else {
            throw RabbitMQUtils.returnErrorValue(
                    "Unsupported type in arguments map passed while declaring a queue.");
        }
    }

    public static Object queueAutoGenerate(Environment environment, BObject clientObj) {
        Channel channel = (Channel) clientObj.getNativeData(RabbitMQConstants.CHANNEL_NATIVE_OBJECT);
        // The queue is named by the server, so every one of them shares the amq.gen-* template
        RabbitMQEventObserver.of(clientObj).tagRuntimeCall(environment,
                RabbitMQEventObserver.queueTemplate("amq.gen-"));
        try {
            AMQP.Queue.DeclareOk result = channel.queueDeclare();
            return StringUtils.fromString(result.getQueue());
        } catch (IOException | ShutdownSignalException exception) {
            RabbitMQMetricsUtil.reportError(channel, RabbitMQObservabilityConstants.ERROR_TYPE_QUEUE_DECLARE);
            return RabbitMQUtils.returnErrorValue("error occurred while declaring the queue: "
                                                          + exception.getMessage());
        }
    }

    public static Object consumeMessage(Environment environment, BObject clientObj, BString queueName,
                                        boolean ackMode, BTypedesc bTypedesc) {
        Channel channel = (Channel) clientObj.getNativeData(RabbitMQConstants.CHANNEL_NATIVE_OBJECT);
        RabbitMQEventObserver observer = RabbitMQEventObserver.of(clientObj);
        observer.tagRuntimeCall(environment, RabbitMQEventObserver.queueTemplate(queueName.getValue()));
        try {
            GetResponse response = channel.basicGet(queueName.getValue(), ackMode);
            RabbitMQTracingUtil.traceClientReceive(environment, channel, queueName.getValue(), response, ackMode);
            if (Objects.isNull(response)) {
                return RabbitMQUtils.returnErrorValue("No messages are found in the queue.");
            }
            observer.received(queueName.getValue(), response.getBody().length,
                    response.getEnvelope().getDeliveryTag(), ackMode, null);
            boolean constraintValidation = (boolean) clientObj.getNativeData(CONSTRAINT_VALIDATION);
            long bindStart = System.nanoTime();
            Object message;
            try {
                message = createAndPopulateMessageRecord(response.getBody(), response.getEnvelope(),
                        response.getProps(), getRecordType(bTypedesc));
                validateConstraints(message, getElementTypeDescFromArrayTypeDesc(bTypedesc), constraintValidation);
            } catch (BError bindingError) {
                observer.bound(queueName.getValue(), null, bindingError, System.nanoTime() - bindStart);
                throw bindingError;
            }
            observer.bound(queueName.getValue(), null, null, System.nanoTime() - bindStart);
            return message;
        } catch (IOException | ShutdownSignalException e) {
            RabbitMQMetricsUtil.reportError(channel, RabbitMQObservabilityConstants.ERROR_TYPE_BASIC_GET);
            return RabbitMQUtils.returnErrorValue("error occurred while retrieving the message: " +
                                                          e.getMessage());
        } catch (BError bError) {
            RabbitMQMetricsUtil.reportError(channel, RabbitMQObservabilityConstants.ERROR_TYPE_BASIC_GET);
            return bError;
        }
    }

    public static Object consumePayload(Environment environment, BObject clientObj, BString queueName,
                                        boolean ackMode, BTypedesc bTypedesc) {
        Channel channel = (Channel) clientObj.getNativeData(RabbitMQConstants.CHANNEL_NATIVE_OBJECT);
        RabbitMQEventObserver observer = RabbitMQEventObserver.of(clientObj);
        observer.tagRuntimeCall(environment, RabbitMQEventObserver.queueTemplate(queueName.getValue()));
        try {
            GetResponse response = channel.basicGet(queueName.getValue(), ackMode);
            RabbitMQTracingUtil.traceClientReceive(environment, channel, queueName.getValue(), response, ackMode);
            if (Objects.isNull(response)) {
                return RabbitMQUtils.returnErrorValue("No messages are found in the queue.");
            }
            observer.received(queueName.getValue(), response.getBody().length,
                    response.getEnvelope().getDeliveryTag(), ackMode, null);
            boolean constraintValidation = (boolean) clientObj.getNativeData(CONSTRAINT_VALIDATION);
            long bindStart = System.nanoTime();
            Object payload;
            try {
                payload = createPayload(response.getBody(), bTypedesc.getDescribingType());
                validateConstraints(payload, getElementTypeDescFromArrayTypeDesc(bTypedesc), constraintValidation);
            } catch (BError bindingError) {
                observer.bound(queueName.getValue(), null, bindingError, System.nanoTime() - bindStart);
                throw bindingError;
            }
            observer.bound(queueName.getValue(), null, null, System.nanoTime() - bindStart);
            return payload;
        } catch (IOException | ShutdownSignalException e) {
            RabbitMQMetricsUtil.reportError(channel, RabbitMQObservabilityConstants.ERROR_TYPE_BASIC_GET);
            return RabbitMQUtils.returnErrorValue("error occurred while retrieving the message: " +
                    e.getMessage());
        } catch (BError bError) {
            RabbitMQMetricsUtil.reportError(channel, RabbitMQObservabilityConstants.ERROR_TYPE_BASIC_GET);
            return bError;
        }
    }

    public static Object basicAck(Environment environment, BObject clientObj, Object ackTarget,
                                  boolean multiple) {
        long deliveryTag = ackTarget instanceof BMap
            ? ((BMap) ackTarget).getIntValue(RabbitMQConstants.DELIVERY_TAG)
            : (long) ackTarget;
        
        Channel channel = (Channel) clientObj.getNativeData(RabbitMQConstants.CHANNEL_NATIVE_OBJECT);
        RabbitMQEventObserver observer = RabbitMQEventObserver.of(clientObj);
        observer.tagRuntimeCall(environment, observer.destinationOf(deliveryTag));
        RabbitMQEventTransaction transaction = RabbitMQUtils.eventTransactionOf(clientObj);
        try {
            channel.basicAck(deliveryTag, multiple);
            RabbitMQMetricsUtil.reportAcknowledgement(channel, RabbitMQObservabilityConstants.ACK);
            RabbitMQTracingUtil.traceSettlement(channel, RabbitMQObservabilityConstants.TYPE_CLIENT,
                    RabbitMQObservabilityConstants.OUTCOME_ACCEPTED, deliveryTag, multiple, environment);
            recordSettlement(transaction, observer, deliveryTag, multiple, RabbitMQEventConstants.OUTCOME_ACCEPTED);
        } catch (IOException | ShutdownSignalException exception) {
            RabbitMQMetricsUtil.reportError(channel, RabbitMQObservabilityConstants.ERROR_TYPE_ACK);
            observer.ackFailed(deliveryTag, multiple);
            return RabbitMQUtils.returnErrorValue(RabbitMQConstants.ACK_ERROR + exception.getMessage());
        }
        return null;
    }

    /**
     * Records a successful basicAck or basicNack: at once, or when its transaction commits.
     *
     * @param transaction the broker transaction the channel was in when the operation was sent, from
     *                    {@link RabbitMQUtils#eventTransactionOf} called before it; {@code null} when it took effect
     *                    at once
     */
    public static void recordSettlement(RabbitMQEventTransaction transaction, RabbitMQEventObserver observer,
                                        long deliveryTag, boolean multiple, String outcome) {
        try {
            if (transaction != null) {
                transaction.settled(observer, deliveryTag, multiple, outcome);
            } else {
                observer.settled(deliveryTag, multiple, outcome);
            }
        } catch (Throwable t) {
            LOG.debug("Failed to record a RabbitMQ settlement", t);
        }
    }

    /**
     * Records a successful publish: at once, or when its transaction commits. A publish enrolls the channel before
     * it is sent, so the transaction is read after the publish.
     */
    private static void recordPublish(BObject owner, RabbitMQEventObserver observer, String exchange, long bytes) {
        try {
            RabbitMQEventTransaction transaction = RabbitMQUtils.eventTransactionOf(owner);
            if (transaction != null) {
                transaction.published(observer, exchange, bytes);
            } else {
                observer.published(exchange, true, bytes);
            }
        } catch (Throwable t) {
            LOG.debug("Failed to record a RabbitMQ publish", t);
        }
    }

    /**
     * Records a nack outcome: requeued messages are released, the others rejected.
     */
    public static String nackOutcome(boolean requeue) {
        return requeue ? RabbitMQEventConstants.OUTCOME_RELEASED : RabbitMQEventConstants.OUTCOME_REJECTED;
    }

    public static Object basicNack(Environment environment, BObject clientObj, Object ackTarget,
                                   boolean multiple, boolean requeue) {
        long deliveryTag = ackTarget instanceof BMap
            ? ((BMap) ackTarget).getIntValue(RabbitMQConstants.DELIVERY_TAG)
            : (long) ackTarget;
        Channel channel = (Channel) clientObj.getNativeData(RabbitMQConstants.CHANNEL_NATIVE_OBJECT);
        RabbitMQEventObserver observer = RabbitMQEventObserver.of(clientObj);
        observer.tagRuntimeCall(environment, observer.destinationOf(deliveryTag));
        RabbitMQEventTransaction transaction = RabbitMQUtils.eventTransactionOf(clientObj);
        try {
            channel.basicNack(deliveryTag, multiple, requeue);
            RabbitMQMetricsUtil.reportAcknowledgement(channel, RabbitMQObservabilityConstants.NACK);
            RabbitMQTracingUtil.traceSettlement(channel, RabbitMQObservabilityConstants.TYPE_CLIENT,
                    RabbitMQTracingUtil.nackOutcome(requeue), deliveryTag, multiple, environment);
            recordSettlement(transaction, observer, deliveryTag, multiple, nackOutcome(requeue));
        } catch (IOException | ShutdownSignalException exception) {
            RabbitMQMetricsUtil.reportError(channel, RabbitMQObservabilityConstants.ERROR_TYPE_NACK);
            observer.ackFailed(deliveryTag, multiple);
            return RabbitMQUtils.returnErrorValue(RabbitMQConstants.NACK_ERROR
                                                          + exception.getMessage());
        }
        return null;
    }

    public static Object exchangeDeclare(Environment environment, BObject clientObj, BString exchangeName,
                                         BString exchangeType, Object exchangeConfig) {
        Channel channel = (Channel) clientObj.getNativeData(RabbitMQConstants.CHANNEL_NATIVE_OBJECT);
        boolean durable = true;
        boolean autoDelete = false;
        Map<String, Object> argumentsMap = null;
        RabbitMQEventObserver.of(clientObj).tagRuntimeCall(environment,
                RabbitMQEventObserver.exchangeTemplate(exchangeName.getValue()));
        RabbitMQTracingUtil.traceResourceInvocation(channel, environment);
        try {
            if (exchangeConfig != null) {
                @SuppressWarnings(RabbitMQConstants.UNCHECKED)
                BMap<BString, Object> config = (BMap<BString, Object>) exchangeConfig;
                durable = config.getBooleanValue(RabbitMQConstants.EXCHANGE_DURABLE);
                autoDelete = config.getBooleanValue(RabbitMQConstants.EXCHANGE_AUTO_DELETE);
                if (config.getMapValue(RabbitMQConstants.EXCHANGE_ARGUMENTS) != null) {
                    argumentsMap =
                            (HashMap<String, Object>) config.getMapValue(RabbitMQConstants.EXCHANGE_ARGUMENTS);
                }
            }
            channel.exchangeDeclare(exchangeName.getValue(), exchangeType.getValue(), durable, autoDelete,
                                    argumentsMap);
            RabbitMQMetricsUtil.reportNewExchange(channel, exchangeName.getValue());
            RabbitMQTracingUtil.traceExchangeResourceInvocation(channel, exchangeName.getValue(), environment);
        } catch (BError | IOException | ShutdownSignalException exception) {
            RabbitMQMetricsUtil.reportError(channel, RabbitMQObservabilityConstants.ERROR_TYPE_EXCHANGE_DECLARE);
            return RabbitMQUtils.returnErrorValue("Error occurred while declaring the exchange: "
                                                          + exception.getMessage());
        }
        return null;
    }

    public static Object queueBind(Environment environment, BObject clientObj, BString queueName, BString exchangeName,
                                   BString bindingKey) {
        Channel channel = (Channel) clientObj.getNativeData(RabbitMQConstants.CHANNEL_NATIVE_OBJECT);
        RabbitMQEventObserver.of(clientObj).tagRuntimeCall(environment,
                RabbitMQEventObserver.queueTemplate(queueName.getValue()));
        try {
            channel.queueBind(queueName.getValue(), exchangeName.getValue(), bindingKey.getValue(), null);
            RabbitMQTracingUtil.traceResourceInvocation(channel, environment);
            RabbitMQTracingUtil.traceQueueBindResourceInvocation(channel, queueName.getValue(), exchangeName.getValue(),
                                                                 bindingKey.getValue(), environment);
        } catch (IOException | ShutdownSignalException exception) {
            RabbitMQMetricsUtil.reportError(channel, RabbitMQObservabilityConstants.ERROR_TYPE_QUEUE_BIND);
            return RabbitMQUtils.returnErrorValue("Error occurred while binding the queue: "
                                                          + exception.getMessage());
        }
        return null;
    }

    public static Object publishNative(Environment environment, BObject channelObj, BMap<BString, Object> message) {
        Channel channel = (Channel) channelObj.getNativeData(RabbitMQConstants.CHANNEL_NATIVE_OBJECT);
        BArray messageContent = message.getArrayValue(RabbitMQConstants.MESSAGE_CONTENT);
        BString exchangeName = message.getStringValue(RabbitMQConstants.MESSAGE_EXCHANGE);
        BString routingKey = message.getStringValue(RabbitMQConstants.MESSAGE_ROUTING_KEY);
        Object properties = message.get(RabbitMQConstants.BASIC_PROPERTIES);
        String defaultExchangeName = "";
        if (exchangeName != null) {
            defaultExchangeName = exchangeName.getValue();
        }
        RabbitMQEventObserver observer = RabbitMQEventObserver.of(channelObj);
        observer.tagRuntimeCall(environment, RabbitMQEventObserver.exchangeTemplate(defaultExchangeName));
        String correlationId = null;
        try {
            AMQP.BasicProperties.Builder builder = new AMQP.BasicProperties.Builder();
            Map<String, Object> headers = new HashMap<>();
            if (properties != null) {
                @SuppressWarnings(RabbitMQConstants.UNCHECKED)
                BMap<BString, Object> basicPropsMap = (BMap) properties;
                String replyTo = null;
                String contentType = null;
                String contentEncoding = null;
                if (basicPropsMap.containsKey(RabbitMQConstants.ALIAS_REPLY_TO)) {
                    replyTo = basicPropsMap.getStringValue(RabbitMQConstants.ALIAS_REPLY_TO).getValue();
                }
                if (basicPropsMap.containsKey(RabbitMQConstants.ALIAS_CONTENT_TYPE)) {
                    contentType = basicPropsMap.getStringValue(RabbitMQConstants.ALIAS_CONTENT_TYPE).getValue();
                }
                if (basicPropsMap.containsKey(RabbitMQConstants.ALIAS_CONTENT_ENCODING)) {
                    contentEncoding = basicPropsMap.getStringValue(RabbitMQConstants.ALIAS_CONTENT_ENCODING)
                            .getValue();
                }
                if (basicPropsMap.containsKey(RabbitMQConstants.ALIAS_CORRELATION_ID)) {
                    correlationId = basicPropsMap.getStringValue(RabbitMQConstants.ALIAS_CORRELATION_ID).getValue();
                }
                if (basicPropsMap.containsKey(RabbitMQConstants.ALIAS_HEADERS)) {
                    @SuppressWarnings(RabbitMQConstants.UNCHECKED)
                    BMap<BString, Object> headersMap = (BMap<BString, Object>) basicPropsMap
                            .getMapValue(RabbitMQConstants.ALIAS_HEADERS);
                    headersMap.entrySet().stream()
                            .filter(entry -> entry.getValue() != null)
                            .forEach(entry -> headers.put(entry.getKey().getValue(),
                                    StringUtils.getStringValue(entry.getValue())));
                }
                if (replyTo != null) {
                    builder.replyTo(replyTo);
                }
                if (contentType != null) {
                    builder.contentType(contentType);
                }
                if (contentEncoding != null) {
                    builder.contentEncoding(contentEncoding);
                }
                if (correlationId != null) {
                    builder.correlationId(correlationId);
                }
            }
            RabbitMQTracingUtil.injectTraceContext(environment, headers);
            if (!headers.isEmpty()) {
                builder.headers(headers);
            }
            RabbitMQUtils.handleTransaction(channelObj);
            AMQP.BasicProperties basicProps = builder.build();
            byte[] messageContentBytes = messageContent.getBytes();
            channel.basicPublish(defaultExchangeName, routingKey.getValue(), basicProps, messageContentBytes);
            RabbitMQMetricsUtil.reportPublish(channel, defaultExchangeName, routingKey.getValue(),
                                              messageContentBytes.length);
            RabbitMQTracingUtil.tracePublishResourceInvocation(channel, defaultExchangeName, routingKey.getValue(),
                                                               correlationId, messageContentBytes.length,
                                                               environment);
            String exchange = defaultExchangeName;
            RabbitMQUtils.linkToTransaction(channelObj, environment,
                    () -> RabbitMQTracingUtil.publishLinks(environment, exchange, routingKey.getValue()));
            // Last in the try: an error before it is counted once, as the failure the caller gets
            recordPublish(channelObj, observer, defaultExchangeName, messageContentBytes.length);
        } catch (IOException | BError | ShutdownSignalException exception) {
            RabbitMQMetricsUtil.reportError(channel, RabbitMQObservabilityConstants.ERROR_TYPE_PUBLISH);
            observer.published(defaultExchangeName, false, 0);
            return RabbitMQUtils.returnErrorValue("Error occurred while publishing the message: "
                                                          + exception.getMessage());
        }
        return null;
    }

    public static Object queueDelete(Environment environment, BObject clientObj, BString queueName, boolean ifUnused,
                                     boolean ifEmpty) {
        Channel channel = (Channel) clientObj.getNativeData(RabbitMQConstants.CHANNEL_NATIVE_OBJECT);
        RabbitMQEventObserver.of(clientObj).tagRuntimeCall(environment,
                RabbitMQEventObserver.queueTemplate(queueName.getValue()));
        try {
            channel.queueDelete(queueName.getValue(), ifUnused, ifEmpty);
            RabbitMQMetricsUtil.reportQueueDeletion(channel, queueName.getValue());
            RabbitMQTracingUtil.traceQueueResourceInvocation(channel, queueName.getValue(), environment);
        } catch (IOException | BError | ShutdownSignalException exception) {
            RabbitMQMetricsUtil.reportError(channel, RabbitMQObservabilityConstants.ERROR_TYPE_QUEUE_DELETE);
            return RabbitMQUtils.returnErrorValue("Error occurred while deleting the queue: "
                                                          + exception.getMessage());
        }
        return null;
    }

    public static Object exchangeDelete(Environment environment, BObject clientObj, BString exchangeName) {
        Channel channel = (Channel) clientObj.getNativeData(RabbitMQConstants.CHANNEL_NATIVE_OBJECT);
        RabbitMQEventObserver.of(clientObj).tagRuntimeCall(environment,
                RabbitMQEventObserver.exchangeTemplate(exchangeName.getValue()));
        try {
            channel.exchangeDelete(exchangeName.getValue());
            RabbitMQMetricsUtil.reportExchangeDeletion(channel, exchangeName.getValue());
            RabbitMQTracingUtil.traceExchangeResourceInvocation(channel, exchangeName.getValue(), environment);
        } catch (IOException | BError | ShutdownSignalException exception) {
            RabbitMQMetricsUtil.reportError(channel, RabbitMQObservabilityConstants.ERROR_TYPE_EXCHANGE_DELETE);
            return RabbitMQUtils.returnErrorValue("Error occurred while deleting the exchange: "
                                                          + exception.getMessage());
        }
        return null;
    }

    public static Object queuePurge(Environment environment, BObject clientObj, BString queueName) {
        Channel channel = (Channel) clientObj.getNativeData(RabbitMQConstants.CHANNEL_NATIVE_OBJECT);
        RabbitMQEventObserver.of(clientObj).tagRuntimeCall(environment,
                RabbitMQEventObserver.queueTemplate(queueName.getValue()));
        try {
            channel.queuePurge(queueName.getValue());
            RabbitMQTracingUtil.traceQueueResourceInvocation(channel, queueName.getValue(), environment);
        } catch (IOException | BError | ShutdownSignalException exception) {
            RabbitMQMetricsUtil.reportError(channel, RabbitMQObservabilityConstants.ERROR_TYPE_QUEUE_PURGE);
            return RabbitMQUtils.returnErrorValue("Error occurred while purging the queue: "
                                                          + exception.getMessage());
        }
        return null;
    }

    public static Object close(Environment environment, BObject clientObj, Object closeCode, Object closeMessage) {
        Channel channel = (Channel) clientObj.getNativeData(RabbitMQConstants.CHANNEL_NATIVE_OBJECT);
        RabbitMQEventObserver.of(clientObj).tagRuntimeCall(environment, null);
        try {
            boolean validCloseCode = closeCode != null && RabbitMQUtils.checkIfInt(closeCode);
            boolean validCloseMessage = closeMessage != null && RabbitMQUtils.checkIfString(closeMessage);
            if (validCloseCode && validCloseMessage) {
                channel.close((int) ((long) closeCode), closeMessage.toString());
            } else {
                channel.close();
            }
            RabbitMQMetricsUtil.reportChannelClose(channel);
        } catch (BError | IOException | ArithmeticException | TimeoutException | ShutdownSignalException exception) {
            RabbitMQMetricsUtil.reportError(channel, RabbitMQObservabilityConstants.ERROR_TYPE_CHANNEL_CLOSE);
            return RabbitMQUtils.returnErrorValue("Error occurred while closing the channel: "
                                                          + exception.getMessage());
        } finally {
            closedIfShut(clientObj, channel);
        }
        return null;
    }

    public static Object abort(Environment environment, BObject clientObj, Object closeCode, Object closeMessage) {
        Channel channel = (Channel) clientObj.getNativeData(RabbitMQConstants.CHANNEL_NATIVE_OBJECT);
        RabbitMQEventObserver.of(clientObj).tagRuntimeCall(environment, null);
        try {
            boolean validCloseCode = closeCode != null && RabbitMQUtils.checkIfInt(closeCode);
            boolean validCloseMessage = closeMessage != null && RabbitMQUtils.checkIfString(closeMessage);
            if (validCloseCode && validCloseMessage) {
                channel.abort((int) ((long) closeCode), closeMessage.toString());
            } else {
                channel.abort();
            }
            RabbitMQMetricsUtil.reportChannelClose(channel);
            return null;
        } catch (BError | IOException | ArithmeticException | ShutdownSignalException exception) {
            RabbitMQMetricsUtil.reportError(channel, RabbitMQObservabilityConstants.ERROR_TYPE_ABORT);
            return RabbitMQUtils.
                    returnErrorValue("Error occurred while aborting the channel: " + exception.getMessage());
        } finally {
            closedIfShut(clientObj, channel);
        }
    }

    // A client whose channel is shut is done: its unsettled messages go back to the queue and its link closes
    private static void closedIfShut(BObject clientObj, Channel channel) {
        try {
            if (channel == null || !channel.isOpen()) {
                RabbitMQEventObserver.of(clientObj).closed();
            }
        } catch (Throwable t) {
            LOG.debug("Failed to record a closed RabbitMQ client", t);
        }
    }

    public static String getConsumerTag(BObject service) {
        String consumerTag = (String) service.getNativeData(RabbitMQConstants.CONSUMER_TAG.getValue());
        if (consumerTag != null) {
            return consumerTag;
        }
        ObjectType serviceType = (ObjectType) TypeUtils.getReferredType(TypeUtils.getType(service));
        @SuppressWarnings("unchecked")
        BMap<BString, Object> serviceConfig = (BMap<BString, Object>) serviceType
                .getAnnotation(StringUtils.fromString(ModuleUtils.getModule().getOrg() + ORG_NAME_SEPARATOR
                        + ModuleUtils.getModule().getName() + VERSION_SEPARATOR +
                        ModuleUtils.getModule().getMajorVersion() + ":" + RabbitMQConstants.SERVICE_CONFIG));
        if (serviceConfig != null && serviceConfig.containsKey(RabbitMQConstants.CONSUMER_TAG)) {
            consumerTag = serviceConfig.getStringValue(RabbitMQConstants.CONSUMER_TAG).getValue();
            if (RabbitMQConstants.EMPTY.equals(consumerTag)) {
                consumerTag = UUID.randomUUID().toString();
            }
            service.addNativeData(RabbitMQConstants.CONSUMER_TAG.getValue(), consumerTag);
            return consumerTag;
        }
        consumerTag = UUID.randomUUID().toString();
        service.addNativeData(RabbitMQConstants.CONSUMER_TAG.getValue(), consumerTag);
        return consumerTag;
    }

    private ChannelUtils() {
    }
}
