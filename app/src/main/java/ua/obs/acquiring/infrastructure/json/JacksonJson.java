package ua.obs.acquiring.infrastructure.json;

import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import ua.obs.acquiring.application.Json;

@Component
class JacksonJson implements Json {
    private final JsonMapper json;
    JacksonJson(JsonMapper json) { this.json = json; }
    @Override public byte[] bytes(Object value) { return json.writeValueAsBytes(value); }
}
