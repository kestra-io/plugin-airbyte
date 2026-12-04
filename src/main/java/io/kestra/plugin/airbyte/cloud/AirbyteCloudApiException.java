package io.kestra.plugin.airbyte.cloud;

import java.nio.charset.StandardCharsets;

import com.airbyte.api.models.errors.SDKError;

/** An Airbyte Cloud API error status. {@link SDKError} has no message of its own, so a failed task would log nothing at INFO or above. */
public class AirbyteCloudApiException extends Exception {
    static final int MAX_BODY_LENGTH = 1000;

    private final int statusCode;

    public AirbyteCloudApiException(SDKError cause) {
        super(describe(cause));
        this.statusCode = cause.code();
        // chaining the SDKError would make Kestra log its toString, which dumps the raw response, as a second ERROR
        setStackTrace(cause.getStackTrace());
    }

    public int getStatusCode() {
        return statusCode;
    }

    public static String describe(Exception e) {
        if (!(e instanceof SDKError error)) {
            return e.getMessage();
        }

        var request = error.rawResponse() == null ? null : error.rawResponse().request();
        var operation = request == null ? "" : " on " + request.method() + " " + request.uri().getPath();
        return "Airbyte Cloud API error " + error.code() + operation + body(error.body());
    }

    private static String body(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        var body = new String(bytes, StandardCharsets.UTF_8).strip();
        if (body.length() > MAX_BODY_LENGTH) {
            body = body.substring(0, MAX_BODY_LENGTH) + "... (" + bytes.length + " bytes)";
        }
        return ": " + body;
    }
}
