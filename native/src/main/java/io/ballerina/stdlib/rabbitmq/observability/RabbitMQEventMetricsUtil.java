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

import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.metrics.DefaultMetricRegistry;
import io.ballerina.runtime.observability.metrics.Gauge;
import io.ballerina.runtime.observability.metrics.MetricId;
import io.ballerina.runtime.observability.metrics.StatisticConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.time.Duration;

import static io.ballerina.stdlib.rabbitmq.observability.RabbitMQEventConstants.NONE;

/**
 * Publishes the {@code event_*} metrics of the Observability Standard for Event Integrations.
 *
 * @since 3.8.0
 */
final class RabbitMQEventMetricsUtil {

    private static final Logger log = LoggerFactory.getLogger(RabbitMQEventMetricsUtil.class);

    private static final StatisticConfig DURATION_STATISTIC_CONFIG = StatisticConfig.builder()
            .percentiles(0.5, 0.75, 0.9, 0.95, 0.99)
            .expiry(Duration.ofMinutes(5))
            .buckets(10)
            .build();
    // A gauge built with no statistic config is emitted as one series; the default config emits twelve
    private static final StatisticConfig[] NO_STATISTICS = new StatisticConfig[0];

    private static volatile String instanceUrl;
    private static volatile boolean instanceUrlResolved;

    private RabbitMQEventMetricsUtil() {
    }

    static String getInstanceUrl() {
        if (!instanceUrlResolved) {
            try {
                instanceUrl = InetAddress.getLocalHost().getHostName();
            } catch (Exception e) {
                instanceUrl = null;
            }
            instanceUrlResolved = true;
        }
        return instanceUrl;
    }

    // event_total carries every key at every stage, with none where a key does not apply; the observer passes none
    // for an empty reason or handler
    static void reportEventStage(RabbitMQEventObserverContext observerContext, String stage, String outcome,
                                 String reason, String handlerName, long count) {
        if (!ObserveUtils.isMetricsEnabled() || count <= 0) {
            return;
        }
        try {
            observerContext.addTag(RabbitMQEventConstants.TAG_EVENT_STAGE, stage);
            observerContext.addTag(RabbitMQEventConstants.TAG_EVENT_OUTCOME, outcome);
            observerContext.addTag(RabbitMQEventConstants.TAG_EVENT_OUTCOME_REASON, reason);
            observerContext.addTag(RabbitMQEventConstants.TAG_HANDLER_NAME, handlerName);
            observerContext.addTag(RabbitMQEventConstants.TAG_EVENT_TYPE, RabbitMQEventConstants.EVENT_TYPE_MESSAGE);
            observerContext.addTag(RabbitMQEventConstants.TAG_EVENT_BACKFILL, NONE);
            DefaultMetricRegistry.getInstance().counter(new MetricId(RabbitMQEventConstants.METRIC_EVENTS[0],
                    RabbitMQEventConstants.METRIC_EVENTS[1], observerContext.getAllTags())).increment(count);
        } catch (Throwable t) {
            log.debug("Failed to report the event stage metric", t);
        }
    }

    static void reportBytesTransferred(RabbitMQEventObserverContext observerContext, String direction, long bytes) {
        if (!ObserveUtils.isMetricsEnabled() || bytes <= 0) {
            return;
        }
        try {
            observerContext.addTag(RabbitMQEventConstants.TAG_DIRECTION, direction);
            DefaultMetricRegistry.getInstance().counter(new MetricId(
                    RabbitMQEventConstants.METRIC_EVENT_BYTES_TRANSFERRED[0],
                    RabbitMQEventConstants.METRIC_EVENT_BYTES_TRANSFERRED[1],
                    observerContext.getAllTags())).increment(bytes);
        } catch (Throwable t) {
            log.debug("Failed to report the bytes transferred metric", t);
        }
    }

    static void reportDatabindingDuration(RabbitMQEventObserverContext observerContext, String handlerName,
                                          String errorType, double durationSecs) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        try {
            observerContext.addTag(RabbitMQEventConstants.TAG_HANDLER_NAME, handlerName);
            observerContext.addTag(RabbitMQEventConstants.TAG_ERROR_TYPE, errorType);
            DefaultMetricRegistry.getInstance().gauge(new MetricId(
                    RabbitMQEventConstants.METRIC_DATABINDING_DURATION[0],
                    RabbitMQEventConstants.METRIC_DATABINDING_DURATION[1],
                    observerContext.getAllTags()), DURATION_STATISTIC_CONFIG).setValue(durationSecs);
        } catch (Throwable t) {
            log.debug("Failed to report the data binding duration metric", t);
        }
    }

    static void reportInternalOperationDuration(RabbitMQEventObserverContext observerContext, String operationType,
                                                String errorType, double durationSecs) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        try {
            observerContext.addTag(RabbitMQEventConstants.TAG_OPERATION_TYPE, operationType);
            observerContext.addTag(RabbitMQEventConstants.TAG_ERROR_TYPE, errorType);
            DefaultMetricRegistry.getInstance().gauge(new MetricId(
                    RabbitMQEventConstants.METRIC_INTERNAL_OPERATION_DURATION[0],
                    RabbitMQEventConstants.METRIC_INTERNAL_OPERATION_DURATION[1],
                    observerContext.getAllTags()), DURATION_STATISTIC_CONFIG).setValue(durationSecs);
        } catch (Throwable t) {
            log.debug("Failed to report the internal operation duration metric", t);
        }
    }

    static void reportLinksActive(RabbitMQEventObserverContext observerContext, int delta) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        try {
            observerContext.addTag(RabbitMQEventConstants.TAG_LINK_KIND, RabbitMQEventConstants.LINK_CONNECTION);
            // A connection is to the broker, not to one queue or exchange
            observerContext.addTag(RabbitMQEventConstants.TAG_DESTINATION_TEMPLATE, NONE);
            Gauge gauge = DefaultMetricRegistry.getInstance().gauge(new MetricId(
                    RabbitMQEventConstants.METRIC_LINKS_ACTIVE[0], RabbitMQEventConstants.METRIC_LINKS_ACTIVE[1],
                    observerContext.getAllTags()), NO_STATISTICS);
            if (delta > 0) {
                gauge.increment();
            } else if (delta < 0) {
                gauge.decrement();
            }
        } catch (Throwable t) {
            log.debug("Failed to report the links active metric", t);
        }
    }

    static void reportInProgress(RabbitMQEventObserverContext observerContext, String inprogressKind, long delta) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        try {
            observerContext.addTag(RabbitMQEventConstants.TAG_INPROGRESS_KIND, inprogressKind);
            DefaultMetricRegistry.getInstance().gauge(new MetricId(RabbitMQEventConstants.METRIC_INPROGRESS[0],
                    RabbitMQEventConstants.METRIC_INPROGRESS[1], observerContext.getAllTags()), NO_STATISTICS)
                    .increment(delta);
        } catch (Throwable t) {
            log.debug("Failed to report the in-progress metric", t);
        }
    }
}
