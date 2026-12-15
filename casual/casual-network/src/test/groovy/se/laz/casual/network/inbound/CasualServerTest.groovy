/*
 * Copyright (c) 2017 - 2026, The casual project. All rights reserved.
 *
 * This software is licensed under the MIT license, https://opensource.org/licenses/MIT
 */

package se.laz.casual.network.inbound

import io.netty.channel.Channel
import io.netty.channel.ChannelFuture
import io.netty.channel.EventLoop
import io.netty.channel.epoll.EpollServerSocketChannel
import jakarta.resource.spi.XATerminator
import jakarta.resource.spi.endpoint.MessageEndpointFactory
import jakarta.resource.spi.work.WorkManager
import se.laz.casual.api.xa.XID
import se.laz.casual.jca.inflow.CasualInboundTransactionRegistry
import se.laz.casual.jca.inflow.XidKey
import se.laz.casual.network.InboundDeactivatedContext
import se.laz.casual.network.InboundTopologyUpdateContext
import se.laz.casual.network.protocol.encoding.CasualMessageEncoder
import se.laz.casual.network.protocol.messages.CasualNWMessageImpl
import se.laz.casual.network.protocol.messages.domain.CasualDomainConnectRequestMessage
import se.laz.casual.network.utils.FakeListener
import spock.lang.Requires
import spock.lang.Shared
import spock.lang.Specification
import spock.util.concurrent.PollingConditions

import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class CasualServerTest extends Specification
{
    @Shared Channel channel
    @Shared CasualServer server
    @Shared UUID correlationId = UUID.randomUUID()
    @Shared UUID domainId = UUID.randomUUID()
    @Shared String domainName = "java"
    @Shared UUID execution = UUID.randomUUID()
    @Shared long protocolVersion = 1000L
    @Shared CasualInboundTransactionRegistry inboundTransactionRegistry

    def setup()
    {
        inboundTransactionRegistry = new CasualInboundTransactionRegistry()
        channel = Mock(Channel)
        channel.close () >> {
            def f = Mock(ChannelFuture)
            f.syncUninterruptibly() >> {
                return f
            }
            return f
        }
        channel.eventLoop() >> {
            def l = Mock(EventLoop)
            l.shutdownGracefully() >> {
                def f = Mock(ChannelFuture)
                f.syncUninterruptibly() >> {
                    return f
                }
                return f
            }
            return l
        }
        server = new CasualServer(channel)
    }

    def 'close'()
    {
        when:
        server.close()
        then:
        noExceptionThrown()
        !channel.isOpen()
    }

    def 'connect and send a message'()
    {
        setup:
        CasualNWMessageImpl<CasualDomainConnectRequestMessage> message = CasualNWMessageImpl.of( correlationId,
                CasualDomainConnectRequestMessage.createBuilder()
                        .withDomainId( domainId )
                        .withDomainName(domainName )
                        .withExecution( execution )
                        .withProtocols(Arrays.asList(protocolVersion))
                        .build()
        )
        def listener = Mock(FakeListener)
        def factory = Mock(MessageEndpointFactory)
        factory.createEndpoint(_) >> {
            return listener
        }
        def xaTerminator = Mock(XATerminator)
        def workManager = Mock(WorkManager)
        server = CasualServer.of(ConnectionInformation.createBuilder()
                                                                  .withPort(0)
                                                                  .withXaTerminator(xaTerminator)
                                                                  .withFactory(factory)
                                                                  .withWorkManager(workManager)
                                                                  .withInboundTransactionRegistry(inboundTransactionRegistry)
                                                                  .build())
        InetSocketAddress address = (InetSocketAddress) server.channel.localAddress()

        when:
        sendMsg(address, message)

        then:
        server.isActive(  )

        when:
        server.close()

        then:
        noExceptionThrown()
        1 * listener.domainConnectRequest(*_)
        !server.isActive(  )
        !server.channel.isOpen()
    }

    @Requires({os.linux})
    def 'connect and send a message using epoll'()
    {
        setup:
        CasualNWMessageImpl<CasualDomainConnectRequestMessage> message = CasualNWMessageImpl.of( correlationId,
                CasualDomainConnectRequestMessage.createBuilder()
                        .withDomainId( domainId )
                        .withDomainName(domainName )
                        .withExecution( execution )
                        .withProtocols(Arrays.asList(protocolVersion))
                        .build()
        )
        def listener = Mock(FakeListener)
        def factory = Mock(MessageEndpointFactory)
        factory.createEndpoint(_) >> {
            return listener
        }
        def xaTerminator = Mock(XATerminator)
        def workManager = Mock(WorkManager)
        server = CasualServer.of(ConnectionInformation.createBuilder()
                .withPort(0)
                .withXaTerminator(xaTerminator)
                .withFactory(factory)
                .withWorkManager(workManager)
                .withUseEpoll( true )
                .withInboundTransactionRegistry(inboundTransactionRegistry)
                .build())
        InetSocketAddress address = (InetSocketAddress) server.channel.localAddress()

        when:
        sendMsg(address, message)

        then:
        server.isActive(  )

        when:
        server.close()

        then:
        noExceptionThrown()
        1 * listener.domainConnectRequest(*_)
        !server.isActive(  )
        !server.channel.isOpen()
    }

    @Requires({os.linux})
    def "Check channel is set."()
    {
        given:
        def listener = Mock(FakeListener)
        def factory = Mock(MessageEndpointFactory)
        factory.createEndpoint(_) >> {
            return listener
        }
        def xaTerminator = Mock(XATerminator)
        def workManager = Mock(WorkManager)

        when:
        server = CasualServer.of(ConnectionInformation.createBuilder()
                .withPort(0)
                .withXaTerminator(xaTerminator)
                .withFactory(factory)
                .withWorkManager(workManager)
                .withUseEpoll( true )
                .withInboundTransactionRegistry(inboundTransactionRegistry)
                .build())
        Channel channel = server.channel

        then:
        channel instanceof EpollServerSocketChannel

    }

    def 'clean peer disconnect clears inbound transaction registry'()
    {
        given:
        CasualNWMessageImpl<CasualDomainConnectRequestMessage> message = CasualNWMessageImpl.of( correlationId,
                CasualDomainConnectRequestMessage.createBuilder()
                        .withDomainId( domainId )
                        .withDomainName( domainName )
                        .withExecution( execution )
                        .withProtocols( Arrays.asList( protocolVersion ) )
                        .build()
        )
        XidKey xidKey = XidKey.of( XID.of( 'gtrid'.getBytes( StandardCharsets.UTF_8 ), 'bqual'.getBytes( StandardCharsets.UTF_8 ), 42L ) )
        CompletableFuture<Channel> serverChildChannel = new CompletableFuture<>()
        def listener = Mock(FakeListener)
        listener.domainConnectRequest( _, _, _ ) >> { msg, Channel ch, holder ->
            InboundDeactivatedContext.add( ch )
            InboundTopologyUpdateContext.add( ch )
            inboundTransactionRegistry.add( ch.id(), xidKey )
            serverChildChannel.complete( ch )
        }
        def factory = Mock(MessageEndpointFactory)
        factory.createEndpoint( _ ) >> listener
        def xaTerminator = Mock(XATerminator)
        def workManager = Mock(WorkManager)
        server = CasualServer.of( ConnectionInformation.createBuilder()
                .withPort( 0 )
                .withXaTerminator( xaTerminator )
                .withFactory( factory )
                .withWorkManager( workManager )
                .withInboundTransactionRegistry( inboundTransactionRegistry )
                .build() )
        InetSocketAddress address = (InetSocketAddress) server.channel.localAddress()
        PollingConditions conditions = new PollingConditions( timeout: 5 )

        when:
        SocketChannel clientSocket = SocketChannel.open( address )
        CasualMessageEncoder.write( clientSocket, message )
        Channel childChannel = serverChildChannel.get( 5, TimeUnit.SECONDS )

        then:
        childChannel != null
        inboundTransactionRegistry.hasPending()
        inboundTransactionRegistry.getPendingTransactionCount() == 1

        when: 'peer closes the TCP connection cleanly (FIN)'
        clientSocket.close()

        then:
        conditions.eventually {
            assert !childChannel.isActive()
            assert !inboundTransactionRegistry.hasPending()
            assert inboundTransactionRegistry.getPendingTransactionCount() == 0
        }

        cleanup:
        clientSocket?.close()
        server?.close()
        InboundDeactivatedContext.clear()
        InboundTopologyUpdateContext.clear()
    }

    def sendMsg(InetSocketAddress address, CasualNWMessageImpl<CasualDomainConnectRequestMessage> msg)
    {
        SocketChannel socketChannel = SocketChannel.open(address)
        CasualMessageEncoder.write(socketChannel, msg)
    }
}