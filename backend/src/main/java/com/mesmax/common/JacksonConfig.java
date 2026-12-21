package com.mesmax.common;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 时间字段的 JSON 读写口径。
 *
 * <p>Spring Boot 的 {@code spring.jackson.date-format} 只对 {@code java.util.Date} 生效，
 * 对 {@code LocalDateTime} 无效：序列化仍是带 {@code T} 的 ISO 串，反序列化也只认 ISO 格式，
 * 而页面输入框提示的是 {@code yyyy-MM-dd HH:mm:ss}，直接提交会 400。
 *
 * <p>这里统一输出为 {@code yyyy-MM-dd HH:mm:ss}，输入交给 {@link DateTimes} 解析
 * （兼容空格 / T / 无秒 / 纯日期，且严格校验日历日期），避免前后端各写一套解析。
 */
@Configuration
public class JacksonConfig {

    private static final DateTimeFormatter OUT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer localDateTimeCustomizer() {
        return builder -> {
            builder.serializerByType(LocalDateTime.class, new JsonSerializer<LocalDateTime>() {
                @Override
                public void serialize(LocalDateTime value, JsonGenerator gen, SerializerProvider serializers)
                        throws IOException {
                    gen.writeString(OUT.format(value));
                }
            });
            builder.deserializerByType(LocalDateTime.class, new JsonDeserializer<LocalDateTime>() {
                @Override
                public LocalDateTime deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
                    String text = p.getValueAsString();
                    if (text == null || text.isBlank()) return null;
                    LocalDateTime v = DateTimes.parseOrNull(text);
                    if (v != null) return v;
                    return (LocalDateTime) ctxt.handleWeirdStringValue(LocalDateTime.class, text.trim(),
                            "时间格式不正确，应形如 2026-09-30 08:30:00 或 2026-09-30T08:30:00");
                }
            });
        };
    }
}
