/*
 * (c) Copyright 2026 Palantir Technologies Inc. All rights reserved.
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

package com.palantir.conjure.java.okhttp;

import com.palantir.conjure.java.api.config.service.TlsKeyExchangeMode;
import com.palantir.conjure.java.client.config.TlsKeyExchangeModes;
import com.palantir.logsafe.Preconditions;
import java.io.IOException;
import java.net.Socket;
import java.util.Objects;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Applies a {@link TlsKeyExchangeMode} to each TLS socket, using {@link TlsKeyExchangeModes#apply}.
 * <p>
 * OkHttp then only sets the enabled protocols and cipher suites (from the client's {@link okhttp3.ConnectionSpec}),
 * and the ALPN protocols, none of which reset the named groups configured here.
 * <p>
 * OkHttp only reuses a pooled connection for an {@link okhttp3.Address} whose socket factory is equal, and all OkHttp
 * clients share a connection pool, so the mode is part of {@link #equals}: a client never reuses a connection that was
 * established in a different mode.
 */
final class TlsKeyExchangeSslSocketFactory extends ForwardingSslSocketFactory {
    private final SSLSocketFactory delegate;
    private final TlsKeyExchangeMode mode;

    TlsKeyExchangeSslSocketFactory(SSLSocketFactory delegate, TlsKeyExchangeMode mode) {
        this.delegate = Preconditions.checkNotNull(delegate, "delegate must not be null");
        this.mode = Preconditions.checkNotNull(mode, "mode must not be null");
    }

    @Override
    SSLSocketFactory getDelegate() {
        return delegate;
    }

    @Override
    Socket wrap(Socket socket) throws IOException {
        if (socket instanceof SSLSocket sslSocket) {
            try {
                SSLParameters sslParameters = sslSocket.getSSLParameters();
                TlsKeyExchangeModes.apply(sslParameters, mode);
                sslSocket.setSSLParameters(sslParameters);
            } catch (IOException | RuntimeException e) {
                closeQuietly(sslSocket, e);
                throw e;
            }
        }
        return socket;
    }

    private static void closeQuietly(Socket socket, Exception cause) {
        try {
            socket.close();
        } catch (IOException e) {
            cause.addSuppressed(e);
        }
    }

    @Override
    public String toString() {
        return "TlsKeyExchangeSslSocketFactory{delegate=" + delegate + ", mode=" + mode + '}';
    }

    @Override
    public int hashCode() {
        return Objects.hash(delegate, mode);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (other == null || getClass() != other.getClass()) {
            return false;
        }
        TlsKeyExchangeSslSocketFactory that = (TlsKeyExchangeSslSocketFactory) other;
        return mode == that.mode && delegate.equals(that.delegate);
    }
}
