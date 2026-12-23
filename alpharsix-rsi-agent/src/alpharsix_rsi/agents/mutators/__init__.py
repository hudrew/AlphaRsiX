from __future__ import annotations

from alpharsix_rsi.agents.mutators.base import (
    EvolutionLevel,
    MutationContext,
    MutationResult,
    MutatorRegistry,
    StrategyMutator,
)
from alpharsix_rsi.agents.mutators.l1_set_mutator import L1SetMutator, propose_l1_set_mutation
from alpharsix_rsi.agents.mutators.l2_dsl_mutator import L2DslMutator, render_l2_entry_filter_mqh
from alpharsix_rsi.agents.mutators.l3_slot_mutator import L3SlotMutator, render_l3_exit_rule_mqh


def create_default_mutator_registry() -> MutatorRegistry:
    registry = MutatorRegistry()
    registry.register(L1SetMutator())
    registry.register(L2DslMutator())
    registry.register(L3SlotMutator())
    return registry


DEFAULT_MUTATOR_REGISTRY = create_default_mutator_registry()

__all__ = [
    "DEFAULT_MUTATOR_REGISTRY",
    "EvolutionLevel",
    "L1SetMutator",
    "L2DslMutator",
    "L3SlotMutator",
    "MutationContext",
    "MutationResult",
    "MutatorRegistry",
    "StrategyMutator",
    "create_default_mutator_registry",
    "propose_l1_set_mutation",
    "render_l2_entry_filter_mqh",
    "render_l3_exit_rule_mqh",
]
