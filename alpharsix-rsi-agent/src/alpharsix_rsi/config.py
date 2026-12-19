from __future__ import annotations

from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_file=".env", env_file_encoding="utf-8", extra="ignore")

    rsi_host: str = Field(default="127.0.0.1", alias="RSI_HOST")
    rsi_port: int = Field(default=8095, alias="RSI_PORT")
    rsi_internal_token: str = Field(default="", alias="RSI_INTERNAL_TOKEN")
    rsi_default_provider: str = Field(default="auto", alias="RSI_DEFAULT_PROVIDER")
    rsi_default_model: str = Field(default="", alias="RSI_DEFAULT_MODEL")
    rsi_max_generations: int = Field(default=20, alias="RSI_MAX_GENERATIONS")
    rsi_early_stop_patience: int = Field(default=5, alias="RSI_EARLY_STOP_PATIENCE")
    rsi_request_timeout_sec: float = Field(default=30.0, alias="RSI_REQUEST_TIMEOUT_SEC")

    deepseek_api_key: str = Field(default="", alias="DEEPSEEK_API_KEY")
    dashscope_api_key: str = Field(default="", alias="DASHSCOPE_API_KEY")
    openai_api_key: str = Field(default="", alias="OPENAI_API_KEY")
    openrouter_api_key: str = Field(default="", alias="OPENROUTER_API_KEY")
    ollama_base_url: str = Field(default="http://127.0.0.1:11434", alias="OLLAMA_BASE_URL")


def get_settings() -> Settings:
    return Settings()
