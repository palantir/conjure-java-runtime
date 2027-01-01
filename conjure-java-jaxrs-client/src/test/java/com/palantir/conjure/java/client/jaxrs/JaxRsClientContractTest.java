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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.palantir.conjure.java.client.jaxrs.ExtensionsWrapper.BeforeAndAfter;
import com.palantir.conjure.java.okhttp.NoOpHostEventsSink;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import java.net.URI;
import java.util.List;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

public final class JaxRsClientContractTest extends TestBase {

    @RegisterExtension
    public final BeforeAndAfter<MockWebServer> server = ExtensionsWrapper.toExtension(new MockWebServer());

    @Test
    public void resolvesInheritedTypesAndCombinesClassAndMethodAnnotations() throws Exception {
        server.getResource().enqueue(new MockResponse().setBody("[\"result\"]"));
        assertThat(client(Items.class).save("a/b", List.of("request"))).containsExactly("result");

        RecordedRequest request = server.getResource().takeRequest(5, TimeUnit.SECONDS);
        assertThat(request.getPath()).isEqualTo("/root/child/base/item-a%2Fb/a%2Fb");
        assertThat(request.getHeader("Accept")).isEqualTo("application/json");
        assertThat(request.getHeader("Content-Type")).isEqualTo("application/json");
        assertThat(request.getBody().readUtf8()).isEqualTo("[\"request\"]");
    }

    @Test
    public void formFieldsUseTheConfiguredJsonMapperAndOmitNulls() throws Exception {
        server.getResource().enqueue(new MockResponse().setResponseCode(204));
        client(Form.class).submit("a + b", null);
        RecordedRequest request = server.getResource().takeRequest(5, TimeUnit.SECONDS);
        assertThat(request.getBody().readUtf8()).isEqualTo("{\"first\":\"a + b\"}");
    }

    @Test
    public void stripsPathRegexAndPreservesEncodedLiterals() throws Exception {
        server.getResource().enqueue(new MockResponse().setResponseCode(204));
        client(Constrained.class).get("a/b", "123");
        assertThat(server.getResource().takeRequest(5, TimeUnit.SECONDS).getPath())
                .isEqualTo("/root/a%2Fb/100%25/%2F/%2B/id-123");
    }

    @Test
    public void combinesClassAndMethodQueriesWithRequestArguments() throws Exception {
        server.getResource().enqueue(new MockResponse().setResponseCode(204));
        client(Search.class).search("a/b", "x+y");

        RecordedRequest request = server.getResource().takeRequest(5, TimeUnit.SECONDS);
        assertThat(request.getRequestUrl().encodedPath()).isEqualTo("/root/search/items/a%2Fb");
        assertThat(request.getRequestUrl().queryParameterNames())
                .containsExactlyInAnyOrder("area", "filter", "tag", "empty");
        assertThat(request.getRequestUrl().queryParameter("area")).isEqualTo("eu");
        assertThat(request.getRequestUrl().queryParameter("filter")).isEqualTo("a=b");
        assertThat(request.getRequestUrl().queryParameter("empty")).isEmpty();
        assertThat(request.getRequestUrl().queryParameterValues("tag")).containsExactly("a&b", "+", "x+y");
    }

    @Test
    public void preservesStaticQueriesAndLiteralHashOnWrites() throws Exception {
        server.getResource().enqueue(new MockResponse().setResponseCode(204));
        client(Operations.class).preview("payload");
        assertThat(server.getResource().takeRequest(5, TimeUnit.SECONDS).getPath())
                .isEqualTo("/root/ops%23part?dryRun=true");
    }

    @Test
    public void rendersQueryPlaceholdersWithRawArguments() throws Exception {
        server.getResource().enqueue(new MockResponse().setResponseCode(204));
        client(Operations.class).lookup("a&b", "a+b");
        RecordedRequest request = server.getResource().takeRequest(5, TimeUnit.SECONDS);
        assertThat(request.getRequestUrl().queryParameter("first")).isEqualTo("a&b");
        assertThat(request.getRequestUrl().queryParameter("second")).isEqualTo("a+b");
        assertThat(request.getRequestUrl().queryParameter("q")).isEqualTo("a+b");
    }

    @Test
    public void relativeUriPrefixesTheMethodPathAndPreservesEncodedSegments() throws Exception {
        Operations operations = client(Operations.class);
        for (String prefix : List.of("other", "/other")) {
            server.getResource().enqueue(new MockResponse().setResponseCode(204));
            operations.write(URI.create(prefix + "/a%2Fb?flag=a%26b"), "payload");
            assertThat(server.getResource().takeRequest(5, TimeUnit.SECONDS).getPath())
                    .isEqualTo("/root/other/a%2Fb/ops?flag=a%26b");
        }
    }

    @Test
    public void invalidUriNeverDispatchesToTheConfiguredServer() {
        Operations operations = client(Operations.class);
        server.getResource().enqueue(new MockResponse().setResponseCode(204));
        assertThatThrownBy(() -> operations.write(null, "payload")).isInstanceOf(IllegalArgumentException.class);
        for (String uri : List.of("https://example.com/other", "//example.com/other", "/other#fragment")) {
            assertThatThrownBy(() -> operations.write(URI.create(uri), "payload"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(server.getResource().getRequestCount()).isZero();
    }

    @Test
    public void rejectsUnsupportedInheritanceBeforeBindingInheritedMethods() {
        assertThatThrownBy(() -> client(Grandchild.class)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client(InheritedDiamond.class)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    public void rejectsMissingDuplicateAndUnusedPathBindingsAtClientCreation() {
        assertThatThrownBy(() -> client(MissingPathBinding.class)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client(DuplicatePathBinding.class)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client(UnusedPathBinding.class)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client(MultipleUris.class)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client(MissingQueryValue.class)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    public void rejectsAmbiguousMethodsBeforeSendingRequests() {
        assertThatThrownBy(() -> client(TwoBodies.class)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client(TwoVerbs.class)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client(FormAndBody.class)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client(BodyAndForm.class)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client(TwoBindings.class)).isInstanceOf(IllegalStateException.class);
        assertThat(server.getResource().getRequestCount()).isZero();
    }

    private <T> T client(Class<T> service) {
        return JaxRsClient.create(
                service,
                AGENT,
                NoOpHostEventsSink.INSTANCE,
                createTestConfig("http://localhost:" + server.getResource().getPort() + "/root"));
    }

    @Path("/base/")
    @Produces("text/plain")
    @Consumes("text/plain")
    public interface Base<T> {
        @POST
        @Path("item-{id}/{id}")
        @Consumes("application/json")
        List<T> save(@PathParam("id") String id, List<T> items);
    }

    @Path("/child")
    @Produces("application/json")
    public interface Items extends Base<String> {}

    public interface Grandchild extends Items {}

    public interface Diamond extends Items, Form {}

    public interface InheritedDiamond extends Diamond {}

    @Path("search/?area=eu")
    public interface Search {
        @GET
        @Path("items/{id: [a-z/?]+}?filter=a=b&tag=a%26b&tag=%2B&empty=")
        void search(@PathParam("id") String id, @QueryParam("tag") String tag);
    }

    public interface Operations {
        @GET
        @Path("ops?first={id}&second={q}")
        void lookup(@PathParam("id") String id, @QueryParam("q") String query);

        @POST
        @Path("ops#part?dryRun=true")
        void preview(String body);

        @POST
        @Path("ops")
        void write(URI destination, String body);
    }

    public interface MissingQueryValue {
        @GET
        @Path("items?flag")
        void get();
    }

    public interface MultipleUris {
        @GET
        void get(URI first, URI second);
    }

    public interface MissingPathBinding {
        @GET
        @Path("items/pre-{id}")
        void get();
    }

    public interface DuplicatePathBinding {
        @GET
        @Path("items/{id}")
        void get(@PathParam("id") String first, @PathParam("id") String second);
    }

    public interface UnusedPathBinding {
        @GET
        void get(@PathParam("unused") String id);
    }

    public interface Form {
        @POST
        void submit(@FormParam("first") String first, @FormParam("second") String second);
    }

    @Path("{ path : [^/]+ }")
    public interface Constrained {
        @GET
        @Path("100%/%2F/%2B/id-{id: [0-9]{1,4}}")
        void get(@PathParam("path") String path, @PathParam("id") String id);
    }

    public interface BodyAndForm {
        @POST
        void send(String body, @FormParam("field") String field);
    }

    public interface TwoBindings {
        @GET
        @Path("{id}")
        void get(@PathParam("id") @QueryParam("id") String id);
    }

    public interface TwoBodies {
        @POST
        void send(String left, String right);
    }

    public interface TwoVerbs {
        @GET
        @POST
        void send();
    }

    public interface FormAndBody {
        @POST
        void send(@FormParam("value") String value, String body);
    }
}
