package com.quant.alpharsix.ai.config;

public class DashScopeProperties {
    private String model = "qwen-plus";
    private String apiKeyEnv = "DASHSCOPE_API_KEY";
    private String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";
    private double temperature = 0.1;

    public String resolveApiKey() {
        if (apiKeyEnv == null || apiKeyEnv.isBlank()) {
            return "";
        }
        String val = System.getenv(apiKeyEnv);
        return val == null ? "" : val.trim();
    }

    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public String getApiKeyEnv() { return apiKeyEnv; }
    public void setApiKeyEnv(String apiKeyEnv) { this.apiKeyEnv = apiKeyEnv; }
    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    public double getTemperature() { return temperature; }
    public void setTemperature(double temperature) { this.temperature = temperature; }
}
