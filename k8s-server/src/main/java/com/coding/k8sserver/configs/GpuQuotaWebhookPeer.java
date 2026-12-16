package com.coding.k8sserver.configs;

import jakarta.servlet.ServletException;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.regex.Pattern;

/** Record the socket peer, even when a proxy or forwarded-header filter rewrites the remote address. */
@Component
public class GpuQuotaWebhookPeer implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {
    public static final String PEER_ADDRESS = GpuQuotaWebhookPeer.class.getName() + ".peer";
    private static final Pattern CALLBACK = Pattern.compile("/admission/gpu/[A-Za-z0-9_-]{1,128}");

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        factory.addEngineValves(new ValveBase(true) {
            @Override
            public void invoke(Request request, Response response) throws IOException, ServletException {
                if ("POST".equals(request.getMethod()) && CALLBACK.matcher(request.getRequestURI()).matches()) {
                    request.setAttribute(PEER_ADDRESS, request.getPeerAddr());
                }
                getNext().invoke(request, response);
            }
        });
    }
}
