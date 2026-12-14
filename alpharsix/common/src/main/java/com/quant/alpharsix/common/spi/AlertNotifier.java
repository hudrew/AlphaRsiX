package com.quant.alpharsix.common.spi;

import com.quant.alpharsix.common.model.AlertSignal;

/**
 * Pluggable SPI for delivering real-time indicator alert signals (in-app store, Webhook, DingTalk/Feishu/Telegram, etc.).
 */
public interface AlertNotifier {
    String notifierId();

    void notifyAlert(AlertSignal signal);
}
