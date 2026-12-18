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

import io.ballerina.runtime.observability.ObserverContext;

import static io.ballerina.stdlib.rabbitmq.observability.RabbitMQEventConstants.NONE;

/**
 * Observer context of an {@code event_*} metric, with the identity and server tags set. It is never given to the
 * runtime, so it needs no span.
 *
 * @since 3.8.0
 */
class RabbitMQEventObserverContext extends ObserverContext {

    RabbitMQEventObserverContext(String type, String serverAddress, String serverPort) {
        addTag(RabbitMQEventConstants.TAG_MODULE, RabbitMQEventConstants.MODULE_RABBITMQ);
        addTag(RabbitMQEventConstants.TAG_PROTOCOL, RabbitMQEventConstants.PROTOCOL_AMQP);
        addTag(RabbitMQEventConstants.TAG_TYPE, type);
        addTag(RabbitMQEventConstants.TAG_SERVER_ADDRESS, serverAddress != null ? serverAddress : NONE);
        addTag(RabbitMQEventConstants.TAG_SERVER_PORT, serverPort != null ? serverPort : NONE);
    }

    RabbitMQEventObserverContext(String type, String serverAddress, String serverPort, String destination,
                                 String destinationKind) {
        this(type, serverAddress, serverPort);
        addTag(RabbitMQEventConstants.TAG_DESTINATION_TEMPLATE,
                destination != null && !destination.isEmpty() ? destination : NONE);
        addTag(RabbitMQEventConstants.TAG_DESTINATION_KIND, destinationKind != null ? destinationKind : NONE);
    }
}
