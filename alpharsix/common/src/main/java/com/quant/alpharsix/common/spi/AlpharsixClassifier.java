package com.quant.alpharsix.common.spi;

import com.quant.alpharsix.common.model.TimeframeAlpharsixState;

/**
 * SPI 2: Pluggable alpharsix classifier (Phase 1: Rule-based hysteresis FSM; Phase 2: ONNX/ML).
 */
public interface AlpharsixClassifier<F> {
    String classifierId();

    TimeframeAlpharsixState classify(F featureSnapshot, TimeframeAlpharsixState previousState);
}
