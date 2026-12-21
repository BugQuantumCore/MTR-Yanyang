package org.mtr.core.servlet;

public enum HttpResponseStatus {

	OK(200, "OK"),
	REDIRECT(301, "Redirect"),
	BAD_REQUEST(400, "Bad Request"),
	NOT_FOUND(404, "Not Found"),
	TOO_MANY_REQUESTS(429, "Too Many Requests"),
	INTERNAL_SERVER_ERROR(500, "Internal Server Error"),
	SERVICE_UNAVAILABLE(503, "Service Unavailable");

	public final int code;
	public final String description;

	HttpResponseStatus(int code, String description) {
		this.code = code;
		this.description = description;
	}
}
