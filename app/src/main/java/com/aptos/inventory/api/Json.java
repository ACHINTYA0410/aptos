package com.aptos.inventory.api;

import java.io.IOException;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;

/** Turns response objects into {@link ApiResponse}s and request bytes into objects. */
@Component
public class Json {

    private final ObjectMapper mapper;

    public Json(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public ApiResponse response(int status, Object body) {
        try {
            return new ApiResponse(status, mapper.writeValueAsBytes(body));
        } catch (IOException e) {
            throw new IllegalStateException("cannot serialise response", e);
        }
    }

    /** Parses a request body; malformed JSON becomes a 400 via {@link BadRequest}. */
    public <T> T read(byte[] body, Class<T> type) {
        try {
            return mapper.readValue(body, type);
        } catch (IOException e) {
            throw new BadRequest("malformed JSON body");
        }
    }
}
