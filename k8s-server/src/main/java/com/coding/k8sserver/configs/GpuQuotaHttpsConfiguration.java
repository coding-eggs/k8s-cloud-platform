package com.coding.k8sserver.configs;

import jakarta.servlet.ServletException;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.util.regex.Pattern;

/** The second connector is for admission only. Business endpoints keep their existing port. */
@Configuration(proxyBeanMethods = false)
public class GpuQuotaHttpsConfiguration {
    public static final String PEER_ADDRESS = GpuQuotaHttpsConfiguration.class.getName() + ".peer";
    private static final Pattern CALLBACK = Pattern.compile("/admission/gpu/[A-Za-z0-9_-]{1,128}");

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> gpuAdmissionHttps(GpuQuotaWebhookProperties settings) {
        return factory -> {
            if (!settings.hasTlsFiles()) return;
            Connector https = new Connector();
            https.setPort(settings.getHttpsPort());
            https.setScheme("https");
            https.setSecure(true);
            var protocol = (AbstractHttp11Protocol<?>) https.getProtocolHandler();
            protocol.setAddress(factory.getAddress());
            protocol.setSSLEnabled(true);

            var host = new SSLHostConfig();
            host.setCertificateVerification("none");
            var cert = new SSLHostConfigCertificate(host, SSLHostConfigCertificate.Type.UNDEFINED);
            cert.setCertificateFile(settings.getTlsCertFile());
            cert.setCertificateKeyFile(settings.getTlsKeyFile());
            host.addCertificate(cert);
            https.addSslHostConfig(host);
            factory.addAdditionalConnectors(https);

            // Check connector identity and raw TCP peer before any forwarded-header processing.
            factory.addEngineValves(new ValveBase(true) {
                @Override
                public void invoke(Request request, Response response) throws IOException, ServletException {
                    boolean callback = "POST".equals(request.getMethod()) && CALLBACK.matcher(request.getRequestURI()).matches();
                    if ((request.getConnector() == https) != callback) {
                        response.setStatus(404);
                        return;
                    }
                    if (callback) request.setAttribute(PEER_ADDRESS, request.getPeerAddr());
                    getNext().invoke(request, response);
                }
            });
        };
    }
}
