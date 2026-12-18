#!/usr/bin/env bash
# L2 incremental Java verification loop: isolated SDK/sampler compilation + core & research JUnit tests (Temurin 25).
set -euo pipefail
export TZ=UTC
cd "$(dirname "$(realpath "$0")")/../../.."

bash alpharsix-research/tools/_internal/check_sdk.sh

MVN_OFFLINE_FLAG=""
if [[ "${ALPHA_OFFLINE:-0}" == "1" ]]; then
  MVN_OFFLINE_FLAG="-o"
fi

mkdir -p "$HOME/.m2"
docker run --rm --network host --user "$(id -u):$(id -g)" -e TZ=UTC -e HOME=/tmp \
  -v "$(pwd)/alpharsix:/work/alpharsix:rw" \
  -v "$HOME/.m2:/tmp/.m2:rw" \
  -w /work/alpharsix \
  --entrypoint mvn \
  maven:3.9-eclipse-temurin-25 \
  -B -ntp $MVN_OFFLINE_FLAG -Dmaven.repo.local=/tmp/.m2/repository -Duser.timezone=UTC \
    -pl common,engine,indicator,backtest -am \
    -DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest="CommonModelContractTest,PrefixInvarianceTest,StateMachineHysteresisAndHaltTest,StreamingIndicatorEngineTest,AlertAndSessionRegressionTest,AiAttributionAnalyzerTest,AcceptanceEvaluatorTest,ForwardSeparationAnalyzerTest,EvaluationTimeSplitTest,AlertQualityEvaluatorTest,HaltToxicityAnalyzerTest,HybridAiAlpharsixAdvisorTest,SessionBriefingCalendarScopeTest,EconomicCalendarServiceTest,MacroFactorServiceTest,Mt5TickProvenanceTest,P1FeaturesTest,DirectionalForecastSynthesizerTest,ForecastAccuracyTrackerTest,ExternalDataSourceHubTest,DataSourceResilienceTest,BrokerTimeConverterTest,MarketGapAndAggregatorTest,AlphaContractsTest,TrainingTickAdmissionTest,AlphaSettlementTest,AlphaReplayGeneralizationTest,BaseTableExporterTest,MicroTableExporterTest,Mt5StrategyControlTest" \
    test

echo "PASS: L2 incremental Java verification complete"
