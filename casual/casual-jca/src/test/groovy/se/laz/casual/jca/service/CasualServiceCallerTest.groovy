/*
 * Copyright (c) 2017 - 2026, The casual project. All rights reserved.
 *
 * This software is licensed under the MIT license, https://opensource.org/licenses/MIT
 */

package se.laz.casual.jca.service

import jakarta.resource.spi.work.WorkManager
import se.laz.casual.api.buffer.CasualBuffer
import se.laz.casual.api.buffer.ServiceReturn
import se.laz.casual.api.buffer.type.JsonBuffer
import se.laz.casual.api.buffer.type.ServiceBuffer
import se.laz.casual.api.flags.AtmiFlags
import se.laz.casual.api.flags.ErrorState
import se.laz.casual.api.flags.Flag
import se.laz.casual.api.flags.ServiceReturnState
import se.laz.casual.api.flags.TransactionState
import se.laz.casual.api.network.protocol.messages.CasualNWMessage
import se.laz.casual.api.network.protocol.messages.exception.CasualProtocolException
import se.laz.casual.api.util.PrettyPrinter
import se.laz.casual.api.xa.XID
import se.laz.casual.config.json.Domain
import se.laz.casual.event.Order
import se.laz.casual.event.ServiceCallEvent
import se.laz.casual.event.ServiceCallEventPublisher
import se.laz.casual.internal.network.NetworkConnection
import se.laz.casual.jca.Address
import se.laz.casual.jca.CasualManagedConnection
import se.laz.casual.jca.CasualManagedConnectionFactory
import se.laz.casual.jca.CasualResourceAdapter
import se.laz.casual.jca.DomainId
import se.laz.casual.jca.InboundContextScope
import se.laz.casual.jca.InboundThreadContext
import se.laz.casual.jca.RuntimeInformation
import se.laz.casual.jca.SpanId
import se.laz.casual.network.ProtocolVersion
import se.laz.casual.network.connection.CasualConnectionException
import se.laz.casual.network.messages.domain.TransactionType
import se.laz.casual.network.protocol.messages.CasualNWMessageImpl
import se.laz.casual.network.protocol.messages.domain.CasualDomainDiscoveryReplyMessage
import se.laz.casual.network.protocol.messages.domain.CasualDomainDiscoveryRequestMessage
import se.laz.casual.network.protocol.messages.domain.Service
import se.laz.casual.network.protocol.messages.service.CasualServiceCallReplyMessage
import se.laz.casual.network.protocol.messages.service.CasualServiceCallRequestMessage
import spock.lang.Shared
import spock.lang.Specification

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException

import static se.laz.casual.test.matchers.CasualNWMessageMatchers.matching
import static spock.util.matcher.HamcrestSupport.expect

class CasualServiceCallerTest extends Specification
{
    @Shared CasualServiceCaller instance
    @Shared CasualManagedConnection connection
    @Shared NetworkConnection networkConnection
    @Shared UUID executionId
    @Shared UUID domainId
    @Shared DomainId domainOne = DomainId.of(UUID.randomUUID())
    @Shared Address addressOne = Address.of("foo","6767")
    @Shared String domainName
    @Shared String serviceName
    @Shared JsonBuffer message
    @Shared CasualServiceCallRequestMessage expectedServiceRequest
    @Shared CasualNWMessageImpl<CasualServiceCallReplyMessage> serviceReply
    @Shared CasualNWMessageImpl<CasualServiceCallRequestMessage> actualServiceRequest
    @Shared CasualNWMessageImpl<CasualDomainDiscoveryRequestMessage> actualDomainDiscoveryRequest
    @Shared CasualDomainDiscoveryRequestMessage expectedDomainDiscoveryRequest
    @Shared CasualNWMessageImpl<CasualDomainDiscoveryReplyMessage> domainDiscoveryReplyFound
    @Shared CasualNWMessageImpl<CasualDomainDiscoveryReplyMessage> domainDiscoveryReplyNotFound
    @Shared mcf
    @Shared ra
    @Shared workManager
    @Shared ServiceCallEventPublisher serviceCallEventPublisher

    def setup()
    {
        RuntimeInformation.setDomainIsBeingShutdown(false)
        ra = new CasualResourceAdapter()
        workManager = Mock(WorkManager)
        ra.workManager = workManager
        mcf = Mock(CasualManagedConnectionFactory){
           getAddress() >> addressOne
        }
        networkConnection = Mock(NetworkConnection){
           getDomainId() >> domainOne
           getProtocolVersion() >> ProtocolVersion.VERSION_1_2
        }
        connection = new CasualManagedConnection( mcf )
        connection.networkConnection =  networkConnection

        instance = CasualServiceCaller.of( connection )
        serviceCallEventPublisher = Mock(ServiceCallEventPublisher)
        instance.setEventPublisher(serviceCallEventPublisher)

        initialiseParameters()
        initialiseExpectedRequests()
        initialiseReplies()
    }

    def initialiseParameters()
    {
        executionId = UUID.randomUUID()
        domainId = UUID.randomUUID()
        domainName = Domain.getName()
        serviceName = "echo"
        message = JsonBuffer.of( "{msg: \"hello echo service.\"}" )
    }

    def initialiseExpectedRequests()
    {
        expectedServiceRequest = CasualServiceCallRequestMessage.createBuilder()
                .setServiceBuffer(ServiceBuffer.of(message.getType(), message.getBytes()))
                .setServiceName(serviceName)
                .setXid( connection.getCurrentXid() )
                .setProtocolVersion(ProtocolVersion.VERSION_1_2)
                .build()
        expectedDomainDiscoveryRequest = CasualDomainDiscoveryRequestMessage.createBuilder()
                .setServiceNames([serviceName])
                .setDomainName(Domain.getName())
                .build()
    }

    def initialiseReplies()
    {
        serviceReply = createServiceCallReplyMessage( ErrorState.OK, TransactionState.TX_ACTIVE, message )
        domainDiscoveryReplyFound = createDomainDiscoveryReply(asServices([serviceName]), ProtocolVersion.VERSION_1_3)
        domainDiscoveryReplyNotFound = createDomainDiscoveryReply(asServices([]), ProtocolVersion.VERSION_1_3)
    }

    List<Service> asServices(List<String> serviceNames)
    {
        List<Service> l = new ArrayList<>()
        for(String s : serviceNames)
        {
            l.add(Service.of(s, '', TransactionType.AUTOMATIC))
        }
        return l
    }

    CasualNWMessageImpl<CasualDomainDiscoveryReplyMessage> createDomainDiscoveryReply(List<Service> services, ProtocolVersion protocolVersion)
    {
        CasualNWMessageImpl.of(executionId,
                CasualDomainDiscoveryReplyMessage.of(executionId, domainId, domainName, protocolVersion)
                                                 .setServices(services))
    }

    CasualNWMessageImpl<CasualServiceCallReplyMessage> createServiceCallReplyMessage(ErrorState errorState, TransactionState transactionState, JsonBuffer message )
    {
        CasualNWMessageImpl.of( executionId,
                CasualServiceCallReplyMessage.createBuilder()
                        .setExecution( executionId )
                        .setError( errorState)
                        .setTransactionState( transactionState )
                        .setXid( XID.NULL_XID )
                        .setServiceBuffer(ServiceBuffer.of(message))
                        .setProtocolVersion(ProtocolVersion.VERSION_1_2)
                        .build()
        )
    }

    CasualNWMessageImpl<CasualServiceCallReplyMessage> createServiceCallReplyMessageError(ErrorState errorState, TransactionState transactionState)
    {
        CasualNWMessageImpl.of( executionId,
                CasualServiceCallReplyMessage.createBuilder()
                        .setExecution( executionId )
                        .setError( errorState)
                        .setTransactionState( transactionState )
                        .setXid( XID.NULL_XID )
                        .setServiceBuffer(ServiceBuffer.empty())
                        .setProtocolVersion(ProtocolVersion.VERSION_1_2)
                        .build()
        )
    }

    def "Tpcall service is available performs service call and returns result of service call."()
    {
        when:
        ServiceReturn<CasualBuffer> result = instance.tpcall( serviceName, message, Flag.of( AtmiFlags.NOFLAG))

        then:
        result != null
        result.getServiceReturnState() == ServiceReturnState.TPSUCCESS

        1 * networkConnection.request( _ ) >> {

            CasualNWMessageImpl<CasualServiceCallRequestMessage> input ->
                actualServiceRequest = input
                return CompletableFuture.completedFuture(serviceReply)
        }
        expect actualServiceRequest, matching( expectedServiceRequest )
        1 * serviceCallEventPublisher.post(_ as ServiceCallEvent) >> { ServiceCallEvent event ->
           event.getService() == serviceName
           event.getCode() == ErrorState.OK.name()
           event.getOrder() == Order.CONCURRENT.value
        }
    }

    def "Tpcall service not available returns TPNOENT"()
    {
        setup:
        serviceReply = createServiceCallReplyMessageError( ErrorState.TPENOENT, TransactionState.ROLLBACK_ONLY)
        when:
        instance.tpcall( serviceName, message, Flag.of( AtmiFlags.NOFLAG))

        then:
        noExceptionThrown()
        1 * networkConnection.request( _ ) >> {
            CasualNWMessageImpl<CasualServiceCallRequestMessage> input ->
                actualServiceRequest = input
                return CompletableFuture.completedFuture(serviceReply)
        }

        expect actualServiceRequest, matching( expectedServiceRequest )
        1 * serviceCallEventPublisher.post(_ as ServiceCallEvent) >> { ServiceCallEvent event ->
           event.getService() == serviceName
           event.getCode() == ErrorState.TPENOENT.name()
           event.getOrder() == Order.CONCURRENT.value
        }
    }

    def "Tpcall service is available performs service call which fails, returns failure result."()
    {
        setup:
        serviceReply = createServiceCallReplyMessageError( ErrorState.TPESVCFAIL, TransactionState.ROLLBACK_ONLY)

        when:
        ServiceReturn<CasualBuffer> result = instance.tpcall( serviceName, message, Flag.of( AtmiFlags.NOFLAG))

        then:
        result != null
        result.getServiceReturnState() == ServiceReturnState.TPFAIL

        1 * networkConnection.request( _ ) >> {
            CasualNWMessageImpl<CasualServiceCallRequestMessage> input ->
                actualServiceRequest = input
                return CompletableFuture.completedFuture(serviceReply)
        }

        expect actualServiceRequest, matching( expectedServiceRequest )
        1 * serviceCallEventPublisher.post(_ as ServiceCallEvent) >> { ServiceCallEvent event ->
           event.getService() == serviceName
           event.getCode() == ErrorState.TPESVCFAIL.name()
           event.getOrder() == Order.CONCURRENT.value
        }
    }

    def "Tpcall with TPNOREPLY - exceptional"()
    {
       when:
       instance.tpcall( serviceName, message, Flag.of( AtmiFlags.TPNOREPLY))
       then:
       def e = thrown(CasualConnectionException)
       e.cause.class == CasualProtocolException.class
       0 * serviceCallEventPublisher.post(_ as ServiceCallEvent)
    }

    def "Tpacall service is available performs service call and returns result of service call."()
    {
        when:
        Optional<ServiceReturn<CasualBuffer>> result = instance.tpacall( serviceName, message, Flag.of( AtmiFlags.NOFLAG)).get()

        then:
        noExceptionThrown()
        result != null
        result.isPresent()
        result.get().getServiceReturnState() == ServiceReturnState.TPSUCCESS

        1 * networkConnection.request( _ ) >> {
            CasualNWMessageImpl<CasualServiceCallRequestMessage> input ->
                actualServiceRequest = input
                return CompletableFuture.completedFuture(serviceReply)
        }

        expect actualServiceRequest, matching( expectedServiceRequest )
        1 * serviceCallEventPublisher.post(_ as ServiceCallEvent) >> { ServiceCallEvent event ->
           event.getService() == serviceName
           event.getCode() == ErrorState.TPESVCFAIL.name()
           event.getOrder() == Order.CONCURRENT.value
        }
    }

   def "Tpacall service is available, flags are TPNOREPLY but missing TPNOTRAN"()
   {
      when:
      instance.tpacall( serviceName, message, Flag.of( AtmiFlags.TPNOREPLY)).get()

      then:
      thrown(CasualProtocolException)
      0 * serviceCallEventPublisher.post(_ as ServiceCallEvent)
   }

   def "Tpacall service is available, flags are TPNOREPLY and TPNOTRAN"()
   {
      when:
      Optional<ServiceReturn<CasualBuffer>> result = instance.tpacall( serviceName, message, Flag.of( AtmiFlags.TPNOREPLY).setFlag (AtmiFlags.TPNOTRAN)).get()

      then:
      noExceptionThrown()
      result != null
      result.isPresent() == false
      1 * serviceCallEventPublisher.post(_ as ServiceCallEvent) >> { ServiceCallEvent event ->
         event.getService() == serviceName
         event.getCode() == ErrorState.TPESVCFAIL.name()
         event.getOrder() == Order.CONCURRENT.value
      }
   }

    def 'tpacall fails'()
    {
        given:
        CasualProtocolException failure = new CasualProtocolException('oopsie')

        when:
        CompletableFuture<Optional<ServiceReturn<CasualBuffer>>> result = instance.tpacall( serviceName, message, Flag.of( AtmiFlags.NOFLAG))

        then:
        noExceptionThrown()
        result.isCompletedExceptionally()

        1 * networkConnection.request( _ ) >> {
            CasualNWMessageImpl<CasualServiceCallRequestMessage> input ->
                actualServiceRequest = input
                CompletableFuture<ServiceReturn<CasualBuffer>> f = new CompletableFuture<>()
                f.completeExceptionally(failure)
                return f
        }
        0 * serviceCallEventPublisher.post(_ as ServiceCallEvent)

        when:
        result.get()

        then:
        ExecutionException e = thrown(ExecutionException)
        e.cause.is(failure)
    }

    def 'serviceExists'()
    {
        when:
        def r = instance.serviceExists(serviceName)
        then:
        noExceptionThrown()
        r == true
        1 * networkConnection.request(_) >> {
            CasualNWMessageImpl<CasualDomainDiscoveryRequestMessage> input ->
                actualDomainDiscoveryRequest = input
                return CompletableFuture.completedFuture(domainDiscoveryReplyFound)
        }
        expect actualDomainDiscoveryRequest, matching(expectedDomainDiscoveryRequest)
        0 * serviceCallEventPublisher.post(_ as ServiceCallEvent)
    }

    def 'serviceExists - not found'()
    {
        when:
        def r = instance.serviceExists(serviceName)
        then:
        noExceptionThrown()
        r == false
        1 * networkConnection.request(_) >> {
            CasualNWMessageImpl<CasualDomainDiscoveryRequestMessage> input ->
                actualDomainDiscoveryRequest = input
                return CompletableFuture.completedFuture(domainDiscoveryReplyNotFound)
        }
        expect actualDomainDiscoveryRequest, matching(expectedDomainDiscoveryRequest)
        0 * serviceCallEventPublisher.post(_ as ServiceCallEvent)
    }

    def 'tpcall fails, exception is wrapped in CasualConnectionException'()
    {
        given:
        CasualProtocolException failure = new CasualProtocolException('oopsie')

        when:
        instance.tpcall( serviceName, message, Flag.of( AtmiFlags.NOFLAG))

        then:
        CasualConnectionException e = thrown(CasualConnectionException)
        e.cause instanceof CompletionException
        e.cause.cause.is(failure)
        1 * networkConnection.request( _ ) >> {
            CompletableFuture<ServiceReturn<CasualBuffer>> f = new CompletableFuture<>()
            f.completeExceptionally(failure)
            return f
        }
        0 * serviceCallEventPublisher.post(_ as ServiceCallEvent)
    }

    def 'service exists fails - exception is wrapped in CasualConnectionException'()
    {
        when:
        instance.serviceExists('foo')
        then:
        thrown(CasualConnectionException)
        1 * networkConnection.request( _ ) >> {
            CompletableFuture<ServiceReturn<CasualBuffer>> f = new CompletableFuture<>()
            f.completeExceptionally(new CasualProtocolException('oopsie'))
            return f
        }
        0 * serviceCallEventPublisher.post(_ as ServiceCallEvent)
    }

    def 'domain is being shutdown, expecting TPENOENT'()
    {
       when:
       RuntimeInformation.setDomainIsBeingShutdown(true)
       Optional<ServiceReturn<CasualBuffer>> result = instance.tpacall( serviceName, message, Flag.of( AtmiFlags.NOFLAG)).get()

       then:
       noExceptionThrown()
       result != null
       result.isPresent()
       result.get().getServiceReturnState() == ServiceReturnState.TPFAIL
       result.get().errorState == ErrorState.TPENOENT

       0 * networkConnection.request( _ ) >> {
          CasualNWMessageImpl<CasualServiceCallRequestMessage> input ->
             actualServiceRequest = input
             return CompletableFuture.completedFuture(serviceReply)
       }

       0 * serviceCallEventPublisher.post(_ as ServiceCallEvent) >> { ServiceCallEvent event ->
          event.getService() == serviceName
          event.getCode() == ErrorState.TPESVCFAIL.name()
          event.getOrder() == Order.CONCURRENT.value
       }

    }

    def "toString test."()
    {
        expect:
        instance.toString().contains( "CasualServiceCaller" )
    }

    def 'tpacall uses propagated inbound execution UUID in both wire request and ServiceCallEvent'()
    {
        given:
        UUID inboundExecution = UUID.randomUUID()
        UUID localExecution = UUID.randomUUID()
        ServiceCallEvent postedEvent = null

        when:
        Optional<ServiceReturn<CasualBuffer>> result
        try (InboundContextScope ignored = InboundContextScope.of(new InboundThreadContext(SpanId.of(), 'parentService', inboundExecution)))
        {
            result = instance.tpacall(serviceName, message, Flag.of(AtmiFlags.NOFLAG), localExecution).get()
        }

        then:
        result.isPresent()
        1 * networkConnection.request(_) >> { CasualNWMessageImpl<CasualServiceCallRequestMessage> input ->
            actualServiceRequest = input
            return CompletableFuture.completedFuture(serviceReply)
        }
        1 * serviceCallEventPublisher.post(_ as ServiceCallEvent) >> { ServiceCallEvent event ->
            postedEvent = event
        }
        actualServiceRequest.getMessage().getExecution() == inboundExecution
        postedEvent != null
        postedEvent.getExecution() == PrettyPrinter.casualStringify(inboundExecution)
        postedEvent.getParent() == 'parentService'
    }

    def 'tpacall does not re-fetch NetworkConnection when reply arrives after managed connection closes'()
    {
        given:
        NetworkConnection v13Connection = Mock(NetworkConnection) {
            getDomainId() >> domainOne
            getProtocolVersion() >> ProtocolVersion.VERSION_1_3
        }
        connection.@networkConnection = v13Connection
        CompletableFuture<CasualNWMessage<CasualServiceCallReplyMessage>> pendingReply = new CompletableFuture<>()
        CasualNWMessageImpl<CasualServiceCallReplyMessage> v13Reply = CasualNWMessageImpl.of(
                executionId,
                CasualServiceCallReplyMessage.createBuilder()
                        .setExecution(executionId)
                        .setError(ErrorState.OK)
                        .setTransactionState(TransactionState.TX_ACTIVE)
                        .setServiceBuffer(ServiceBuffer.of(message))
                        .setProtocolVersion(ProtocolVersion.VERSION_1_3)
                        .setUserSuppliedError(42L)
                        .build()
        )
        ServiceCallEvent postedEvent = null

        when: 'async call is issued while connected, then managed connection clears its networkConnection before reply arrives'
        CompletableFuture<Optional<ServiceReturn<CasualBuffer>>> resultFuture =
                instance.tpacall(serviceName, message, Flag.of(AtmiFlags.NOFLAG))
        connection.@networkConnection = null
        pendingReply.complete(v13Reply)
        Optional<ServiceReturn<CasualBuffer>> result = resultFuture.get()

        then:
        1 * v13Connection.request(_) >> pendingReply
        1 * serviceCallEventPublisher.post(_ as ServiceCallEvent) >> { ServiceCallEvent event ->
            postedEvent = event
        }
        result.isPresent()
        result.get().getServiceReturnState() == ServiceReturnState.TPSUCCESS
        result.get().getUserDefinedCode() == 42L
        postedEvent != null
        postedEvent.getUserDefinedCode() == Optional.of(42L)
        connection.@networkConnection == null
    }

    def 'tpacall completes normally even when publishing ServiceCallEvent throws'()
    {
        when:
        Optional<ServiceReturn<CasualBuffer>> result =
                instance.tpacall(serviceName, message, Flag.of(AtmiFlags.NOFLAG)).get()

        then:
        1 * networkConnection.request(_) >> CompletableFuture.completedFuture(serviceReply)
        1 * serviceCallEventPublisher.post(_ as ServiceCallEvent) >> { throw new RuntimeException('event store failure') }
        result.isPresent()
        result.get().getServiceReturnState() == ServiceReturnState.TPSUCCESS
    }

    def 'tpacall with TPNOREPLY and TPNOTRAN completes normally even when publishing ServiceCallEvent throws'()
    {
        when:
        Optional<ServiceReturn<CasualBuffer>> result =
                instance.tpacall(serviceName, message, Flag.of(AtmiFlags.TPNOREPLY).setFlag(AtmiFlags.TPNOTRAN)).get()

        then:
        1 * networkConnection.requestNoReply(_)
        1 * serviceCallEventPublisher.post(_ as ServiceCallEvent) >> { throw new RuntimeException('event store failure') }
        result.isEmpty()
    }

    def 'tpacall completes exceptionally instead of hanging when reply processing throws'()
    {
        given:
        CasualNWMessage<CasualServiceCallReplyMessage> malformedReply = Mock(CasualNWMessage) {
            getMessage() >> null
        }

        when:
        CompletableFuture<Optional<ServiceReturn<CasualBuffer>>> result =
                instance.tpacall(serviceName, message, Flag.of(AtmiFlags.NOFLAG))

        then:
        1 * networkConnection.request(_) >> CompletableFuture.completedFuture(malformedReply)
        result.isDone()
        result.isCompletedExceptionally()
        0 * serviceCallEventPublisher.post(_ as ServiceCallEvent)

        when:
        result.get()

        then:
        ExecutionException e = thrown(ExecutionException)
        e.cause instanceof NullPointerException
    }
}
