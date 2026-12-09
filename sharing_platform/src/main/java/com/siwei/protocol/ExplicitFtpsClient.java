package com.siwei.protocol;

import java.io.*;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Base64;
import javax.net.ssl.*;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.io.SocketOutputStream;

final class ExplicitFtpsClient extends FTPClient {
    private final SSLSocketFactory tls;

    ExplicitFtpsClient(String fingerprint) throws IOException {
        if (fingerprint == null || !fingerprint.matches("SHA256:[A-Za-z0-9+/]{43}"))
            throw new IOException("FTPS_CERTIFICATE_PIN_REQUIRED");
        byte[] pin = Base64.getDecoder().decode(fingerprint.substring("SHA256:".length()));
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[] {new X509TrustManager() {
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                @Override public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                    throw new CertificateException("FTPS_UNEXPECTED_CLIENT_CERTIFICATE");
                }
                @Override public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                    if (chain == null || chain.length == 0) throw new CertificateException("FTPS_CERTIFICATE_MISSING");
                    chain[0].checkValidity();
                    try {
                        byte[] actual = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                        if (!MessageDigest.isEqual(pin, actual)) throw new CertificateException("FTPS_CERTIFICATE_PIN_MISMATCH");
                    } catch (java.security.NoSuchAlgorithmException e) { throw new CertificateException(e); }
                }
            }}, null);
            tls = context.getSocketFactory();
        } catch (GeneralSecurityException e) { throw new IOException("FTPS_TLS_UNAVAILABLE", e); }
        setIpAddressFromPasvResponse(false);
    }

    @Override protected void _connectAction_() throws IOException {
        String timeout = "FTP_WELCOME_TIMEOUT";
        try {
            super._connectAction_();
            timeout = "FTPS_AUTH_TLS_TIMEOUT";
            if (sendCommand("AUTH", "TLS") != 234) throw new IOException("FTPS_AUTH_TLS_REJECTED");
            timeout = "FTPS_TLS_HANDSHAKE_TIMEOUT";
            _socket_ = encrypt(_socket_);
        } catch (SocketTimeoutException error) { throw new StageTimeout(timeout, error); }
        _input_ = _socket_.getInputStream();
        _output_ = _socket_.getOutputStream();
        _controlInput_ = new BufferedReader(new InputStreamReader(_input_, getControlEncoding()));
        _controlOutput_ = new BufferedWriter(new OutputStreamWriter(_output_, getControlEncoding()));
    }

    void protectDataChannel() throws IOException {
        if (sendCommand("PBSZ", "0") != 200 || sendCommand("PROT", "P") != 200)
            throw new IOException("FTPS_DATA_PROTECTION_REJECTED");
    }

    static final class StageTimeout extends SocketTimeoutException {
        StageTimeout(String code, SocketTimeoutException cause) {
            super(code);
            initCause(cause);
        }
    }

    @Override protected Socket _openDataConnection_(String command, String argument) throws IOException {
        Socket socket = super._openDataConnection_(command, argument);
        return socket == null ? null : encrypt(socket);
    }

    @Override protected OutputStream _storeFileStream(String command, String path) throws IOException {
        SSLSocket socket = (SSLSocket) _openDataConnection_(command, path);
        if (socket == null) return null;
        return new SocketOutputStream(socket, socket.getOutputStream()) {
            @Override public void close() throws IOException {
                try (SSLSocket data = socket) {
                    // Finish the TLS upload cleanly before the server sends its final FTP reply.
                    data.shutdownOutput();
                    if (data.getInputStream().read() != -1) throw new IOException("FTPS_UNEXPECTED_UPLOAD_DATA");
                }
            }
        };
    }

    private SSLSocket encrypt(Socket raw) throws IOException {
        // Use the control peer as the TLS cache key so data channels can resume its authenticated session.
        try {
            SSLSocket encrypted = (SSLSocket) tls.createSocket(raw, _hostname_, getRemotePort(), true);
            encrypted.setEnabledProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
            encrypted.startHandshake();
            return encrypted;
        } catch (IOException | RuntimeException failure) {
            try { raw.close(); } catch (IOException closing) { failure.addSuppressed(closing); }
            throw failure;
        }
    }
}
