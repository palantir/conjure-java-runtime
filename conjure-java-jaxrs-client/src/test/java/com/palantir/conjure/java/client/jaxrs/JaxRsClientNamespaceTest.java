/*
 * (c) Copyright 2027 Palantir Technologies Inc. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.palantir.conjure.java.client.jaxrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.palantir.conjure.java.okhttp.NoOpHostEventsSink;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;

public final class JaxRsClientNamespaceTest extends TestBase {
    @Test
    public void javaxService() throws Exception {
        verifyRequest(JavaxService.class);
    }

    @Test
    public void jakartaService() throws Exception {
        verifyRequest(JakartaService.class);
    }

    @Test
    public void mixedService() throws Exception {
        verifyRequest(MixedService.class);
    }

    private static void verifyRequest(Class<? extends Service> type) throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(
                    new MockResponse().setHeader("Content-Type", "text/plain").setBody("saved"));
            Service client = JaxRsClient.create(
                    type, AGENT, NoOpHostEventsSink.INSTANCE, createTestConfig("http://localhost:" + server.getPort()));

            assertThat(client.submit("a/b", "one two", "token", "value")).isEqualTo("saved");

            RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
            assertThat(request.getMethod()).isEqualTo("POST");
            assertThat(request.getPath()).isEqualTo("/items/a%2Fb?filter=one%20two");
            assertThat(request.getHeader("X-Token")).isEqualTo("token");
            assertThat(request.getHeader("Accept")).isEqualTo("text/plain");
            assertThat(request.getHeader("Content-Type")).isEqualTo("application/vnd.example+json");
            assertThat(request.getBody().readUtf8()).isEqualTo("{\"label\":\"value\"}");
        }
    }

    private interface Service {
        String submit(String id, String filter, String token, String label);
    }

    @javax.ws.rs.Path("items")
    @javax.ws.rs.Consumes("application/vnd.example+json")
    @javax.ws.rs.Produces("text/plain")
    private interface JavaxService extends Service {
        @Override
        @javax.ws.rs.POST
        @javax.ws.rs.Path("{id}")
        String submit(
                @javax.ws.rs.PathParam("id") String id,
                @javax.ws.rs.QueryParam("filter") String filter,
                @javax.ws.rs.HeaderParam("X-Token") String token,
                @javax.ws.rs.FormParam("label") String label);
    }

    @Path("items")
    @Consumes("application/vnd.example+json")
    @Produces("text/plain")
    private interface JakartaService extends Service {
        @Override
        @POST
        @Path("{id}")
        String submit(
                @PathParam("id") String id,
                @QueryParam("filter") String filter,
                @HeaderParam("X-Token") String token,
                @FormParam("label") String label);
    }

    @javax.ws.rs.Path("items")
    @Consumes("application/vnd.example+json")
    @javax.ws.rs.Produces("text/plain")
    private interface MixedService extends Service {
        @Override
        @javax.ws.rs.POST
        @Path("{id}")
        String submit(
                @javax.ws.rs.PathParam("id") String id,
                @QueryParam("filter") String filter,
                @javax.ws.rs.HeaderParam("X-Token") String token,
                @FormParam("label") String label);
    }
}
