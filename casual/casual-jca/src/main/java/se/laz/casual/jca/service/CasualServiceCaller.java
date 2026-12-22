/*
 * Copyright (c) 2017 - 2026, The casual project. All rights reserved.
 *
 * This software is licensed under the MIT license, https://opensource.org/licenses/MIT
 */

package se.laz.casual.jca.service;

import se.laz.casual.api.CasualServiceApi;
import se.laz.casual.api.buffer.CasualBuffer;
import se.laz.casual.api.buffer.ServiceReturn;
import se.laz.casual.api.buffer.type.ServiceBuffer;
import se.laz.casual.api.flags.AtmiFlags;
import se.laz.casual.api.flags.ErrorState;
import se.laz.casual.api.flags.Flag;
import se.laz.casual.api.flags.ServiceReturnState;
import se.laz.casual.api.network.protocol.messages.CasualNWMessage;
import se.laz.casual.api.network.protocol.messages.exception.CasualProtocolException;
import se.laz.casual.api.service.ServiceDetails;
import se.laz.casual.api.util.PrettyPrinter;
import se.laz.casual.config.ConfigurationOptions;
import se.laz.casual.config.ConfigurationService;
import se.laz.casual.event.Order;
import se.laz.casual.event.ServiceCallEvent;
import se.laz.casual.event.ServiceCallEventPublisher;
import se.laz.casual.event.ServiceCallEventStoreFactory;
import se.laz.casual.internal.network.NetworkConnection;
import se.laz.casual.info.CasualInfo;
import se.laz.casual.info.Connection;
import se.laz.casual.jca.CasualManagedConnection;
import se.laz.casual.jca.RuntimeInformation;
import se.laz.casual.network.ProtocolVersion;
import se.laz.casual.network.connection.CasualConnectionException;
import se.laz.casual.network.protocol.messages.CasualNWMessageImpl;
import se.laz.casual.network.protocol.messages.domain.CasualDomainDiscoveryReplyMessage;
import se.laz.casual.network.protocol.messages.domain.CasualDomainDiscoveryRequestMessage;
import se.laz.casual.network.protocol.messages.domain.Service;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallReplyMessage;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallRequestMessage;

import javax.transaction.xa.Xid;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;

import static se.laz.casual.network.ProtocolVersion.VERSION_1_3;

public class CasualServiceCaller implements CasualServiceApi
{
    private static final Logger LOG = Logger.getLogger(CasualServiceCaller.class.getName());
    private static final String SERVICE_NAME_LITERAL = " serviceName: ";
    private ServiceCallEventPublisher  eventPublisher;
    private final CasualManagedConnection connection;

    private CasualServiceCaller(CasualManagedConnection connection)
    {
        this.connection = connection;
    }

    public static CasualServiceCaller of(CasualManagedConnection connection)
    {
        return new CasualServiceCaller(connection);
    }

    @Override
    public ServiceReturn<CasualBuffer> tpcall(String serviceName, CasualBuffer data, Flag<AtmiFlags> flags)
    {
        return tpcall(serviceName, data, flags, UUID.randomUUID());
    }

    @Override
    public ServiceReturn<CasualBuffer> tpcall(String serviceName, CasualBuffer data, Flag<AtmiFlags> flags, UUID execution)
    {
        try
        {
            throwIfTpCallFlagsInvalid(serviceName, flags);
            if(RuntimeInformation.isDomainBeingShutdown())
            {
                return tpenoent();
            }
            return issueAsyncCall(serviceName, data, flags, execution).join().orElseThrow(() -> new CasualConnectionException("result is missing, it should always be returned"));
        }
        catch (Exception e)
        {
            throw new CasualConnectionException(e);
        }
    }

    @Override
    public CompletableFuture<Optional<ServiceReturn<CasualBuffer>>> tpacall(String serviceName, CasualBuffer data, Flag<AtmiFlags> flags)
    {
        return tpacall(serviceName, data, flags, UUID.randomUUID());
    }

    @Override
    public CompletableFuture<Optional<ServiceReturn<CasualBuffer>>> tpacall(String serviceName, CasualBuffer data, Flag<AtmiFlags> flags, UUID execution)
    {
        throwIfTpacallFlagsInvalid(serviceName, flags);
        if(RuntimeInformation.isDomainBeingShutdown())
        {
            CompletableFuture<Optional<ServiceReturn<CasualBuffer>>> future = new CompletableFuture<>();
            Optional<ServiceReturn<CasualBuffer>> noentry = Optional.of(tpenoent());
            future.complete(noentry);
            return future;
        }
        return issueAsyncCall(serviceName, data, flags, execution);
    }

    private CompletableFuture<Optional<ServiceReturn<CasualBuffer>>> issueAsyncCall(String serviceName, CasualBuffer data, Flag<AtmiFlags> flags, UUID execution)
    {
        UUID corrId = UUID.randomUUID();
        boolean noReply = flags.isSet(AtmiFlags.TPNOREPLY);
        final Xid xid = connection.getCurrentXid();
        NetworkConnection networkConnection = connection.getNetworkConnection();
        ProtocolVersion protocolVersion = networkConnection.getProtocolVersion();

        OutboundContext outboundContext = OutboundContextCreator.create(execution, protocolVersion);

        String spanId = outboundContext.span() == null ? null : outboundContext.span().asHex();
        String parentSpanId = outboundContext.parentSpan() == null ? null : outboundContext.parentSpan().asHex();
        ServiceCallEvent.Builder eventBuilder = ServiceCallEvent.createBuilder()
                .withTransactionId(xid)
                .withExecution(outboundContext.execution())
                .withParent(outboundContext.parentName())
                .withService(serviceName)
                .withPending(0)
                .withOrder(Order.CONCURRENT)
                .withSpanId(spanId)
                .withParentSpanId(parentSpanId)
                .start();

        CasualNWMessage<CasualServiceCallRequestMessage> requestMessage = createServiceCallRequest(
                corrId, serviceName, data, flags, xid, outboundContext, protocolVersion);
        LOG.finest(() -> "issuing service call request, corrid: " + PrettyPrinter.casualStringify(corrId) + SERVICE_NAME_LITERAL + serviceName);

        if (noReply)
        {
            networkConnection.requestNoReply(requestMessage);
            publishNoReplyEvent(eventBuilder);
            return CompletableFuture.completedFuture(Optional.empty());
        }

        return networkConnection.<CasualServiceCallReplyMessage, CasualServiceCallRequestMessage>request(requestMessage)
                .thenApply(reply -> {
                    LOG.finest(() -> "service call request ok for corrid: " + PrettyPrinter.casualStringify(corrId) + SERVICE_NAME_LITERAL + serviceName);
                    ServiceReturn<CasualBuffer> serviceReturn = toServiceReturn(reply);
                    publishReplyEvent(eventBuilder, reply.getMessage(), protocolVersion);
                    return Optional.of(serviceReturn);
                })
                // Observes failures from both the network request itself and reply handling in thenApply.
                .whenComplete((ignored, throwable) -> {
                    if (throwable != null)
                    {
                        LOG.warning(() -> "service call request failed for corrid: " + PrettyPrinter.casualStringify(corrId) + SERVICE_NAME_LITERAL + serviceName);
                    }
                });
    }

    private void publishReplyEvent(ServiceCallEvent.Builder eventBuilder,
                                   CasualServiceCallReplyMessage replyMessage,
                                   ProtocolVersion protocolVersion)
    {
        eventBuilder.withCode(replyMessage.getError())
                    .end();
        if (protocolVersion.isGreaterThanOrEqualTo(VERSION_1_3))
        {
            eventBuilder.withUserCode(replyMessage.getUserDefinedCode());
        }
        getEventPublisher().post(eventBuilder.build());
    }

    private void publishNoReplyEvent(ServiceCallEvent.Builder eventBuilder)
    {
        eventBuilder.withCode(ErrorState.OK)
                    .end();
        getEventPublisher().post(eventBuilder.build());
    }

    private void throwIfTpCallFlagsInvalid(String serviceName, Flag<AtmiFlags> flags)
    {
        if(flags.isSet(AtmiFlags.TPNOREPLY))
        {
            throw new CasualProtocolException("tpCall to: + " + serviceName + " with TPNOREPLY - not allowed, should use tpacall");
        }
    }

    private void throwIfTpacallFlagsInvalid(String serviceName, Flag<AtmiFlags> flags)
    {
        if(flags.isSet(AtmiFlags.TPNOREPLY) && !flags.isSet(AtmiFlags.TPNOTRAN))
        {
            throw new CasualProtocolException("tpacall to: " + serviceName + " with TPNOREPLY but missing TPNOTRAN - not allowed");
        }
    }

    @Override
    public boolean serviceExists(String serviceName)
    {
        try
        {
            return serviceExists(UUID.randomUUID(), serviceName);
        }
        catch (Exception e)
        {
            throw new CasualConnectionException(e);
        }
    }

    @Override
    public List<ServiceDetails> serviceDetails(String serviceName)
    {
        List<ServiceDetails> serviceDetailsList = new ArrayList<>();

        CasualNWMessage<CasualDomainDiscoveryReplyMessage> replyMsg = serviceDiscovery(UUID.randomUUID(), serviceName);
        replyMsg
                .getMessage()
                .getServices()
                .forEach(service -> serviceDetailsList.add(
                        ServiceDetails.createBuilder()
                                .withName(service.getName())
                                .withCategory(service.getCategory())
                                .withTransactionType(service.getTransactionType())
                                .withTimeout(service.getTimeout())
                                .withHops(service.getHops()).build()));
        // Add discovered service to local storage:
        serviceDetailsList.forEach(serviceDetails -> CasualInfo.addService(se.laz.casual.info.Service.newBuilder(serviceDetails, se.laz.casual.info.Order.CONCURRENT)
                .connection(new Connection.Builder()
                        .domainId( connection.getNetworkConnection().getDomainId() )
                        .protocolVersion( connection.getNetworkConnection().getProtocolVersion() )
                        .hostName( connection.getManagedConnectionFactory().getHostName() )
                        .portNumber( connection.getManagedConnectionFactory().getPortNumber() )
                        .build()).build()));
        return serviceDetailsList;
    }

    @Override
    public String toString()
    {
        return "CasualServiceCaller{" +
                "connection=" + connection +
                '}';
    }

    private CasualNWMessage<CasualServiceCallRequestMessage> createServiceCallRequest(UUID corrid,
                                                                                      String serviceName,
                                                                                      CasualBuffer data,
                                                                                      Flag<AtmiFlags> flags,
                                                                                      Xid transactionId,
                                                                                      OutboundContext outboundContext,
                                                                                      ProtocolVersion protocolVersion)
    {
        Duration timeout = Duration.of(connection.getTransactionTimeout(), ChronoUnit.SECONDS);
        CasualServiceCallRequestMessage.Builder serviceRequestMessageBuilder = CasualServiceCallRequestMessage.createBuilder()
                .setExecution(outboundContext.execution())
                .setServiceBuffer(ServiceBuffer.of(data))
                .setServiceName(serviceName)
                .setParentName(outboundContext.parentName())
                .setXid(transactionId)
                .setTimeout(timeout.toNanos())
                .setXatmiFlags(flags)
                .setProtocolVersion(protocolVersion);
        if (protocolVersion.isGreaterThanOrEqualTo(VERSION_1_3))
        {
            serviceRequestMessageBuilder.setParentSpan(outboundContext.span());
        }
        return CasualNWMessageImpl.of(corrid, serviceRequestMessageBuilder.build());
    }

    private CasualNWMessage<CasualDomainDiscoveryReplyMessage> serviceDiscovery(UUID corrid, String serviceName)
    {
        LOG.finest(() -> "issuing domain discovery, corrid: " + PrettyPrinter.casualStringify(corrid) + SERVICE_NAME_LITERAL + serviceName);

        CasualDomainDiscoveryRequestMessage requestMsg = CasualDomainDiscoveryRequestMessage.createBuilder()
                .setExecution(UUID.randomUUID())
                .setDomainId(ConfigurationService.getConfiguration( ConfigurationOptions.CASUAL_DOMAIN_ID ).getId())
                .setDomainName(ConfigurationService.getConfiguration( ConfigurationOptions.CASUAL_DOMAIN_NAME ))
                .setServiceNames(Arrays.asList(serviceName))
                .build();
        CasualNWMessage<CasualDomainDiscoveryRequestMessage> msg = CasualNWMessageImpl.of(corrid, requestMsg);
        CompletableFuture<CasualNWMessage<CasualDomainDiscoveryReplyMessage>> replyMsgFuture = connection.getNetworkConnection().request(msg);

        CasualNWMessage<CasualDomainDiscoveryReplyMessage> replyMsg = replyMsgFuture.join();
        LOG.finest(() -> "domain discovery ok for corrid: " + PrettyPrinter.casualStringify(corrid) + SERVICE_NAME_LITERAL + serviceName);
        return replyMsg;
    }

    private boolean serviceExists(UUID corrid, String serviceName)
    {
        CasualNWMessage<CasualDomainDiscoveryReplyMessage> replyMsg = serviceDiscovery(corrid, serviceName);
        return replyMsg.getMessage().getServices().stream()
                .map(Service::getName)
                .anyMatch(v -> v.equals(serviceName));
    }

    private ServiceReturn<CasualBuffer> toServiceReturn(CasualNWMessage<CasualServiceCallReplyMessage> v)
    {
        CasualServiceCallReplyMessage serviceReplyMessage = v.getMessage();
        return new ServiceReturn<>(serviceReplyMessage.getServiceBuffer(), (serviceReplyMessage.getError() == ErrorState.OK) ? ServiceReturnState.TPSUCCESS : ServiceReturnState.TPFAIL, serviceReplyMessage.getError(), serviceReplyMessage.getUserDefinedCode());
    }

    private ServiceReturn<CasualBuffer> tpenoent()
    {
        return new ServiceReturn<>(ServiceBuffer.empty(), ServiceReturnState.TPFAIL, ErrorState.TPENOENT, 0L);
    }

    ServiceCallEventPublisher getEventPublisher()
    {
        if(eventPublisher == null)
        {
            UUID domainId = ConfigurationService.getConfiguration( ConfigurationOptions.CASUAL_DOMAIN_ID ).getId();
            eventPublisher = ServiceCallEventPublisher.of(ServiceCallEventStoreFactory.getStore(domainId));
        }
        return eventPublisher;
    }

    void setEventPublisher(ServiceCallEventPublisher eventPublisher)
    {
        this.eventPublisher = eventPublisher;
    }
}
