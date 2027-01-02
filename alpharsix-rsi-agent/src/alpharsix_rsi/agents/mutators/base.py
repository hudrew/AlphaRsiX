from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Literal, Protocol

from alpharsix_rsi.domain.schemas import (
    HypothesisSpec,
    L2DslRenderRequest,
    L3SlotRenderRequest,
)

EvolutionLevel = Literal["L1_SET", "L2_DSL", "L3_SLOT_CODE"]


@dataclass(frozen=True)
class MutationContext:
    symbol: str
    dataset_role: str
    generation: int
    base_set_content: str
    param_bounds: dict[str, Any]
    max_mutated_params: int
    hypothesis: HypothesisSpec
    past_trials: list[dict[str, Any]] = field(default_factory=list)
    l2_dsl: L2DslRenderRequest | None = None
    l3_exit: L3SlotRenderRequest | None = None
    timeframe: str | None = None
    target_param_keys: list[str] = field(default_factory=list)
    research_prompt: str | None = None
    l1_param_targets: dict[str, float] = field(default_factory=dict)


@dataclass(frozen=True)
class MutationResult:
    mutation_type: EvolutionLevel
    artifact_content: str
    diff_text: str
    artifact_sha256: str
    audit_source: str
    mutated_count: int
    mutated_keys: list[str]
    search_engine: str
    mutated_params: dict[str, Any] = field(default_factory=dict)


class StrategyMutator(Protocol):
    """Plugin interface for L1/L2/L3 strategy mutation generators (Open/Closed Principle)."""

    level: EvolutionLevel

    def mutate(self, ctx: MutationContext) -> MutationResult: ...


class MutatorRegistry:
    """Registry decoupling campaign orchestration from concrete L1/L2/L3 mutator implementations."""

    def __init__(self) -> None:
        self._mutators: dict[EvolutionLevel, StrategyMutator] = {}

    def register(self, mutator: StrategyMutator) -> None:
        self._mutators[mutator.level] = mutator

    @staticmethod
    def normalize_level(raw_level: str) -> EvolutionLevel:
        norm = (raw_level or "L1_SET").strip().upper()
        if norm in ("L2", "L2_DSL"):
            return "L2_DSL"
        if norm in ("L3", "L3_SLOT_CODE"):
            return "L3_SLOT_CODE"
        return "L1_SET"

    def get(self, raw_level: str) -> StrategyMutator:
        level = self.normalize_level(raw_level)
        if level not in self._mutators:
            raise KeyError(f"No StrategyMutator registered for level '{level}'")
        return self._mutators[level]
