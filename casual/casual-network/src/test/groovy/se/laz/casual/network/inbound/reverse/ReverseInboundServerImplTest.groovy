/*
 * Copyright (c) 2026, The casual project. All rights reserved.
 *
 * This software is licensed under the MIT license, https://opensource.org/licenses/MIT
 */

package se.laz.casual.network.inbound.reverse

import io.netty.channel.Channel
import io.netty.channel.epoll.EpollEventLoopGroup
import jakarta.resource.spi.XATerminator
import jakarta.resource.spi.endpoint.MessageEndpointFactory
import jakarta.resource.spi.work.WorkManager
import se.laz.casual.api.xa.XID
import se.laz.casual.config.ConfigurationOptions
import se.laz.casual.config.ConfigurationService
import se.laz.casual.jca.RuntimeInformation
import se.laz.casual.jca.inflow.CasualInboundTransactionRegistry
import se.laz.casual.jca.inflow.XidKey
import se.laz.casual.network.EventLoopClient
import se.laz.casual.network.EventLoopFactory
import se.laz.casual.network.InboundDeactivatedContext
import se.laz.casual.network.InboundTopologyUpdateContext
import se.laz.casual.network.ProtocolVersion
import se.laz.casual.network.reverse.inbound.ReverseInboundListener
import se.laz.casual.network.reverse.inbound.ReverseInboundServer
import spock.lang.Specification
import spock.util.concurrent.PollingConditions

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

class ReverseInboundServerImplTest extends Specification
{
   ServerSocket peerServerSocket
   Socket acceptedPeerSocket
   ReverseInboundServer server

   def setupSpec()
   {
      ConfigurationService.setConfiguration( ConfigurationOptions.CASUAL_OUTBOUND_UNMANAGED, true )
   }

   def cleanupSpec()
   {
      ConfigurationService.reload()
   }

   def cleanup()
   {
      server?.deactivate()
      acceptedPeerSocket?.close()
      peerServerSocket?.close()
      InboundDeactivatedContext.clear()
      InboundTopologyUpdateContext.clear()
      RuntimeInformation.setDomainIsBeingShutdown( false )
   }

   def 'clean peer disconnect clears inbound transaction registry and notifies listener'()
   {
      given:
      RuntimeInformation.setDomainIsBeingShutdown( true )
      peerServerSocket = new ServerSocket( 0, 5, InetAddress.getLoopbackAddress() )
      CasualInboundTransactionRegistry registry = new CasualInboundTransactionRegistry()
      AtomicBoolean disconnectedCalled = new AtomicBoolean( false )
      ReverseInboundListener listener = createListener( disconnectedCalled )
      ReverseInboundConnectionInformation ci = createConnectionInfo( peerServerSocket.getLocalPort(), registry )
      server = ReverseInboundServerImpl.of( ci, listener, { Mock( WorkManager ) } )
      acceptedPeerSocket = peerServerSocket.accept()
      Channel channel = ( server as ReverseInboundServerImpl ).@channel
      InboundDeactivatedContext.add( channel )
      InboundTopologyUpdateContext.add( channel )
      registry.add( channel.id(), createXidKey( 'gtrid-1', 'bqual-1', 42L ) )
      PollingConditions conditions = new PollingConditions( timeout: 5 )

      expect:
      registry.hasPending()
      registry.getPendingTransactionCount() == 1

      when: 'remote peer closes the connection cleanly (TCP FIN)'
      acceptedPeerSocket.close()

      then:
      conditions.eventually {
         assert !channel.isActive()
         assert !registry.hasPending()
         assert registry.getPendingTransactionCount() == 0
         assert disconnectedCalled.get()
      }
   }

   def 'deactivate clears inbound transaction registry without notifying disconnect listener'()
   {
      given:
      RuntimeInformation.setDomainIsBeingShutdown( false )
      peerServerSocket = new ServerSocket( 0, 5, InetAddress.getLoopbackAddress() )
      CasualInboundTransactionRegistry registry = new CasualInboundTransactionRegistry()
      AtomicBoolean disconnectedCalled = new AtomicBoolean( false )
      ReverseInboundListener listener = createListener( disconnectedCalled )
      ReverseInboundConnectionInformation ci = createConnectionInfo( peerServerSocket.getLocalPort(), registry )
      server = ReverseInboundServerImpl.of( ci, listener, { Mock( WorkManager ) } )
      acceptedPeerSocket = peerServerSocket.accept()
      Channel channel = ( server as ReverseInboundServerImpl ).@channel
      InboundDeactivatedContext.add( channel )
      InboundTopologyUpdateContext.add( channel )
      registry.add( channel.id(), createXidKey( 'gtrid-2', 'bqual-2', 99L ) )
      PollingConditions conditions = new PollingConditions( timeout: 5 )

      expect:
      registry.hasPending()
      registry.getPendingTransactionCount() == 1

      when: 'reverse inbound server is explicitly deactivated'
      server.deactivate()

      then:
      conditions.eventually {
         assert !channel.isOpen()
         assert !registry.hasPending()
         assert registry.getPendingTransactionCount() == 0
      }
      !disconnectedCalled.get()
   }

   private ReverseInboundConnectionInformation createConnectionInfo( int port, CasualInboundTransactionRegistry registry )
   {
      boolean useEpoll = EventLoopFactory.getInstance( EventLoopClient.REVERSE_INBOUND ) instanceof EpollEventLoopGroup
      return ReverseInboundConnectionInformation.createBuilder()
              .withAddress( InetSocketAddress.createUnresolved( '127.0.0.1', port ) )
              .withProtocolVersion( ProtocolVersion.VERSION_1_5 )
              .withFactory( Mock( MessageEndpointFactory ) )
              .withXaTerminator( Mock( XATerminator ) )
              .withWorkManager( Mock( WorkManager ) )
              .withDomainId( UUID.randomUUID() )
              .withDomainName( 'test-domain' )
              .withUseEpoll( useEpoll )
              .withMaxBackoffMillils( 1000L )
              .withInboundTransactionRegistry( registry )
              .build()
   }

   private static XidKey createXidKey( String gtrid, String bqual, long formatType )
   {
      return XidKey.of( XID.of( gtrid.getBytes( StandardCharsets.UTF_8 ), bqual.getBytes( StandardCharsets.UTF_8 ), formatType ) )
   }

   private static ReverseInboundListener createListener( AtomicBoolean disconnectedCalled )
   {
      return new ReverseInboundListener() {
         @Override
         void connected( ReverseInboundServer s )
         {}

         @Override
         void disconnected( ReverseInboundServer s )
         {
            disconnectedCalled.set( true )
         }
      }
   }
}
