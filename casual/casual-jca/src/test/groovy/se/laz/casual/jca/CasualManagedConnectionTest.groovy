/*
 * Copyright (c) 2017 - 2026, The casual project. All rights reserved.
 *
 * This software is licensed under the MIT license, https://opensource.org/licenses/MIT
 */

package se.laz.casual.jca

import jakarta.resource.NotSupportedException
import jakarta.resource.ResourceException
import jakarta.resource.spi.CommException
import jakarta.resource.spi.ConnectionEvent
import jakarta.resource.spi.ConnectionEventListener
import se.laz.casual.api.flags.XAFlags
import se.laz.casual.api.xa.XAReturnCode
import se.laz.casual.api.xa.XID
import se.laz.casual.internal.network.NetworkConnection
import se.laz.casual.jca.pool.NetworkConnectionPool
import se.laz.casual.jca.pool.NetworkPoolHandler
import se.laz.casual.jca.pool.ReferenceCountedNetworkConnection
import se.laz.casual.network.outbound.NettyNetworkConnection
import se.laz.casual.network.protocol.messages.CasualNWMessageImpl
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackReplyMessage
import spock.lang.Shared
import spock.lang.Specification

import javax.transaction.xa.XAResource
import javax.transaction.xa.Xid
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture

class CasualManagedConnectionTest extends Specification
{

    @Shared CasualManagedConnection instance
    @Shared CasualManagedConnectionFactory managedConnectionFactory
    @Shared DomainId domainId

    def setup()
    {
        // note: @ for field not getter
        NetworkPoolHandler.getInstance().@pools.clear()
        managedConnectionFactory = Mock(CasualManagedConnectionFactory){
           getAddress() >> Mock(Address)
        }
        instance = new CasualManagedConnection( managedConnectionFactory )
        domainId = DomainId.of(UUID.randomUUID())
        NetworkConnection networkConnection = Mock( ){
           isActive() >> true
           getDomainId() >> domainId
        }
        instance.networkConnection = networkConnection
    }

    def "GetNetworkConnection returns same instance."()
    {
        when:
        NetworkConnection first = instance.getNetworkConnection()
        NetworkConnection second = instance.getNetworkConnection()

        then:
        first != null
        second != null
        first == second

    }

    def "GetConnection"()
    {
        when:
        Object connection = instance.getConnection( null, null)

        then:
        connection instanceof CasualConnectionImpl
        ((CasualConnectionImpl)connection).getManagedConnection() == instance
    }

    def "GetConnection ping failure"()
    {
        setup:
        NetworkConnection networkConnection = Mock( )
        networkConnection.isActive() >> false
        instance.networkConnection = networkConnection
        when:
        instance.getConnection( null, null)
        then:
        thrown(ResourceException)
    }

    def "AssociateConnection with null throws NullPointerException"()
    {
        when:
        instance.associateConnection( null )

        then:
        thrown NullPointerException
    }

    def "AssociateConnection with the wrong class of Connection"()
    {
        when:
        instance.associateConnection( "a string which clearly isn't a connection." )

        then:
        thrown ResourceException
    }

    def "AssociateConnection with a managed connection factory instance and the connection now has a reference to it."()
    {
        setup:
        CasualManagedConnection initial = new CasualManagedConnection( managedConnectionFactory )
        instance != initial
        CasualConnectionImpl connection = new CasualConnectionImpl( initial )
        connection.getManagedConnection() == initial

        when:
        instance.associateConnection( connection )

        then:
        connection.getManagedConnection() == instance

    }

    def "Cleanup test"()
    {
        CasualConnectionImpl connection = instance.getConnection( null, null )
        connection.isInvalid() == false

        when:
        instance.cleanup()

        then:
        connection.isInvalid() == true
    }

    def "Destroy"()
    {
        setup:
        NetworkConnection networkConnection = Mock( )
        instance.networkConnection = networkConnection

        when:
        instance.destroy()

        then:
        1 * networkConnection.close()

    }

    def "Destroy unregisters listener before closing ReferenceCountedNetworkConnection"()
    {
        setup:
        ReferenceCountedNetworkConnection networkConnection = Mock(ReferenceCountedNetworkConnection)
        instance.networkConnection = networkConnection

        when:
        instance.destroy()

        then:
        1 * networkConnection.removeListener(instance)
        then:
        1 * networkConnection.close()
        instance.@networkConnection == null
    }

    def "casualNotAvailable unregisters listener and closes ReferenceCountedNetworkConnection"()
    {
        setup:
        ReferenceCountedNetworkConnection networkConnection = Mock(ReferenceCountedNetworkConnection)
        instance.networkConnection = networkConnection

        when:
        instance.casualNotAvailable()

        then:
        1 * networkConnection.removeListener(instance)
        then:
        1 * networkConnection.close()
        instance.@networkConnection == null
    }

    def "GetLogWriter is initially null."()
    {
        expect:
        instance.getLogWriter() == null
    }

    def "SetLogWriter saves the print write which can be the retrieved with get."()
    {
        setup:
        File f = File.createTempFile( "printwriter", "txt" )
        PrintWriter p = new PrintWriter( f )

        when:
        instance.setLogWriter( p )

        then:
        instance.getLogWriter() == p
    }

    def "GetLocalTransaction throws NotSupportedException as this is not supported."()
    {
        when:
        instance.getLocalTransaction()

        then:
        thrown NotSupportedException
    }

    def "GetXAResource"()
    {
        when:
        XAResource resource = instance.getXAResource()
        XAResource resource2 = instance.getXAResource()

        then:
        resource != null
        resource2 != null
        resource == resource2
    }

    def "GetCurrentXid when no XAResource returns null xid."()
    {
        expect:
        instance.getCurrentXid() == XID.NULL_XID
    }

    def "GetCurrentXid XAResource exists and returns XAResource XID."()
    {
        setup:
        Xid xid = XID.of('global-tx'.getBytes(StandardCharsets.UTF_8), 'branch-1'.getBytes(StandardCharsets.UTF_8), 0)
        CasualXAResource resource = instance.getXAResource()
        CasualNWMessageImpl<CasualTransactionResourceRollbackReplyMessage> rollbackReply = CasualNWMessageImpl.of(
                UUID.randomUUID(),
                CasualTransactionResourceRollbackReplyMessage.of(UUID.randomUUID(), xid, 0, XAReturnCode.XA_OK)
        )

        when:
        resource.start( xid, 0 )
        then:
        instance.getCurrentXid() == xid
        instance.getCurrentXid() != XID.NULL_XID
        CasualResourceManager.getInstance().hasPending()

        when:
        resource.end(xid, XAFlags.TMSUCCESS.value)
        then:
        instance.getCurrentXid() == XID.NULL_XID
        CasualResourceManager.getInstance().hasPending()

        when:
        resource.rollback(xid)
        then:
        1 * instance.networkConnection.request(_) >> CompletableFuture.completedFuture(rollbackReply)
        !CasualResourceManager.getInstance().hasPending()
    }

    def "GetMetaData returns an object."()
    {
        expect:
        instance.getMetaData() != null
    }

    def "CloseHandle sends a connection close event."()
    {
        setup:
        CasualConnection connection = instance.getConnection( null, null )
        ConnectionEventListener listener = Mock(ConnectionEventListener)
        instance.addConnectionEventListener( listener )
        ConnectionEvent event

        when:
        instance.closeHandle( connection )

        then:
        1 * listener.connectionClosed( _ ) >> { args -> event = args[0] }
        verifyConnectionEvent( event )
    }

    def verifyConnectionEvent( ConnectionEvent event )
    {
        event.getSource() == instance
        event.getId() == ConnectionEvent.CONNECTION_CLOSED
    }

    def "CloseHandle sends a connection close event to all registered ConnectionEventListeners."()
    {
        setup:
        CasualConnection connection = instance.getConnection(null, null)
        ConnectionEventListener listener = Mock(ConnectionEventListener)
        ConnectionEventListener listener2 = Mock(ConnectionEventListener)
        instance.addConnectionEventListener(listener)
        instance.addConnectionEventListener(listener2)
        ConnectionEvent event1, event2

        when:
        instance.closeHandle(connection)

        then:
        1 * listener.connectionClosed(_) >> { args -> event1 = args[0] }
        verifyConnectionEvent( event1 )

        1 * listener2.connectionClosed(_) >> { args -> event2 = args[0] }
        verifyConnectionEvent( event2 )
    }

    def "CloseHandle sends a connection close event to only still registered ConnectionEventListeners."()
    {
        setup:
        CasualConnection connection = instance.getConnection( null, null )
        ConnectionEventListener listener = Mock(ConnectionEventListener)
        ConnectionEventListener listener2 = Mock(ConnectionEventListener)
        instance.addConnectionEventListener( listener )
        instance.addConnectionEventListener( listener2 )
        ConnectionEvent event

        when:
        instance.removeConnectionEventListener( listener2 )
        instance.closeHandle( connection )

        then:
        1 * listener.connectionClosed( _ ) >> { args -> event = args[0] }
        verifyConnectionEvent( event )

        0 * listener2.connectionClosed( _ )
    }

    def "Equals and HashCode tests confirm only equal through referential equality."()
    {
        setup:
        CasualManagedConnection instance2 = new CasualManagedConnection( managedConnectionFactory )

        expect:
        instance.equals( instance )
        ! instance.equals( null )
        ! instance.equals( instance2 )

        instance.hashCode() == instance.hashCode()
        instance.hashCode() != instance2.hashCode()
    }

    def 'getDomainId returns the correct domainId'()
    {
       when:
       def id = instance.getDomainId()
       then:
       id == instance.getNetworkConnection().getDomainId()
    }

    def "toString test."()
    {
        expect:
        instance.toString().contains( "CasualManagedConnection" )
    }

    def "Transaction Timeout"()
    {
        given:
        int timeout = 100

        when:
        int actual = instance.getTransactionTimeout(  )

        then:
        actual == 0

        when:
        instance.setTransactionTimeout( timeout )
        actual = instance.getTransactionTimeout(  )

        then:
        actual == timeout
    }

    def 'getConnection over an empty reverse pool throws, works once an EIS connects without a configured pool size'()
    {
        given:
        def poolName = 'empty-reverse-pool'
        NetworkConnectionPool pool = NetworkPoolHandler.getInstance().getOrCreateReversePool(poolName)
        CasualManagedConnectionFactory mcf = Mock(CasualManagedConnectionFactory) {
            getAddress() >> Mock(Address)
            getNetworkConnectionPoolName() >> poolName
        }
        CasualManagedConnection connection = new CasualManagedConnection(mcf)

        when: 'allocation fails as there is nothing in the pool ( no EIS has connected yet)'
        connection.getConnection(null, null)

        then: 'it fails like a normal outbound whose remote is down, staying retryable'
        thrown(CommException)
        // note, @ sign to force using the field instead of calling the getter
        connection.@networkConnection == null

        when: 'an EIS connects'
        DomainId domainId = DomainId.of(UUID.randomUUID())
        pool.addConnectionForReversePool(Mock(NettyNetworkConnection) {
            getDomainId() >> domainId
            isActive() >> true
        })
        CasualRequestInfo requestInfo = CasualRequestInfo.of(domainId)
        Object handle = connection.getConnection(null, requestInfo)

        then:
        handle instanceof CasualConnectionImpl
        connection.getDomainId() == domainId
        connection.pinnedDomainId.get() == domainId
    }

    def 'a different domain request cannot change an established managed connection pin'()
    {
        given:
        DomainId otherDomainId = DomainId.of(UUID.randomUUID())
        CasualConnection first = instance.getConnection(null, CasualRequestInfo.of(domainId))
        def originalNetworkConnection = instance.getNetworkConnection()

        when:
        instance.getConnection(null, CasualRequestInfo.of(otherDomainId))

        then:
        thrown(ResourceException)
        instance.getPinnedDomainId() == Optional.of(domainId)
        instance.getNetworkConnection().is(originalNetworkConnection)

        when:
        CasualConnection second = instance.getConnection(null, CasualRequestInfo.of(domainId))

        then:
        second != null
        instance.getPinnedDomainId() == Optional.of(domainId)

        cleanup:
        first?.close()
        second?.close()
    }

}
