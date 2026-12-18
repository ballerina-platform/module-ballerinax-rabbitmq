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

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.Envelope;
import io.ballerina.runtime.observability.ObservabilityConstants;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Tests the listener side of trace propagation: the trace context a publisher put in the message headers becomes the
 * parent of the handler span. The mock tracer of the Ballerina tests propagates nothing (its propagators are no-op),
 * so this handoff is tested here.
 */
public class RabbitMQTracePropagationTest {

    private static final String TRACEPARENT = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";

    @Test
    public void testTraceHeadersAreReadFromTheMessage() {
        Map<String, Object> headers = new HashMap<>();
        headers.put("traceparent", TRACEPARENT);
        // AMQP delivers string headers as bytes (LongString); both forms must read as text
        headers.put("tracestate", "vendor=value".getBytes(StandardCharsets.UTF_8));
        headers.put("baggage", "user=alice");
        headers.put("x-other", "kept out");

        Map<String, String> traceHeaders = RabbitMQObservabilityUtil.traceHeadersOf(properties(headers));

        Assert.assertEquals(traceHeaders, Map.of("traceparent", TRACEPARENT, "tracestate", "vendor=value",
                "baggage", "user=alice"));
    }

    @Test
    public void testNoTraceparentMeansNoParent() {
        Assert.assertTrue(RabbitMQObservabilityUtil.traceHeadersOf(properties(Map.of("tracestate", "a=b")))
                .isEmpty(), "Trace state without a traceparent is not a trace context.");
        Assert.assertTrue(RabbitMQObservabilityUtil.traceHeadersOf(properties(null)).isEmpty());
        Assert.assertTrue(RabbitMQObservabilityUtil.traceHeadersOf(null).isEmpty());
    }

    @Test
    public void testHandlerContextCarriesThePublishersTraceContext() throws UnknownHostException {
        RabbitMQDeliveryObserverContext context = new RabbitMQDeliveryObserverContext(channel(), "orders",
                "onMessage", new Envelope(7, false, "events", "orders"),
                properties(Map.of("traceparent", TRACEPARENT)), 12);

        Assert.assertEquals(context.getProperty(ObservabilityConstants.PROPERTY_TRACE_PROPERTIES),
                Map.of("traceparent", TRACEPARENT), "The runtime must start the handler span under the publisher.");
    }

    @Test
    public void testHandlerContextWithoutTraceContextStartsANewTrace() throws UnknownHostException {
        RabbitMQDeliveryObserverContext context = new RabbitMQDeliveryObserverContext(channel(), "orders",
                "onMessage", new Envelope(8, false, "events", "orders"), properties(null), 12);

        Assert.assertNull(context.getProperty(ObservabilityConstants.PROPERTY_TRACE_PROPERTIES));
    }

    private static AMQP.BasicProperties properties(Map<String, Object> headers) {
        return new AMQP.BasicProperties.Builder().headers(headers).build();
    }

    private static Channel channel() throws UnknownHostException {
        InetAddress address = InetAddress.getByName("127.0.0.1");
        Connection connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getAddress" -> address;
                    case "getPort" -> 5672;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "test connection";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        return (Channel) Proxy.newProxyInstance(Channel.class.getClassLoader(), new Class<?>[]{Channel.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getConnection" -> connection;
                    case "getChannelNumber" -> 1;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "test channel";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
