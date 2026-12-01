/*
 * Copyright (c) 2017 - 2026, The casual project. All rights reserved.
 *
 * This software is licensed under the MIT license, https://opensource.org/licenses/MIT
 */

package se.laz.casual.jca

import se.laz.casual.api.flags.Flag
import se.laz.casual.api.flags.XAFlags
import se.laz.casual.api.xa.XAReturnCode
import se.laz.casual.api.xa.XID
import se.laz.casual.internal.network.NetworkConnection
import se.laz.casual.network.protocol.messages.CasualNWMessageImpl
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitReplyMessage
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitRequestMessage
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareReplyMessage
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareRequestMessage
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackReplyMessage
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackRequestMessage
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

import javax.transaction.xa.XAException
import javax.transaction.xa.XAResource
import javax.transaction.xa.Xid
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture

class CasualXAResourceTest extends Specification
{
    @Shared CasualManagedConnectionFactory mcf
    @Shared CasualXAResource instance
    @Shared CasualManagedConnection managedConnection
    @Shared NetworkConnection networkConnection
    @Shared Address domainOne = Address.of('foo', 2134)
    @Shared Xid xid1, xid2
    @Shared CasualNWMessageImpl<CasualTransactionResourcePrepareRequestMessage> expectedPrepareRequestMessage
    @Shared CasualNWMessageImpl<CasualTransactionResourcePrepareRequestMessage> actualPrepareRequestMessage
    @Shared CasualNWMessageImpl<CasualTransactionResourcePrepareReplyMessage> prepareReplyMessage
    @Shared CasualNWMessageImpl<CasualTransactionResourceRollbackRequestMessage> expectedRollbackRequestMessage
    @Shared CasualNWMessageImpl<CasualTransactionResourceRollbackRequestMessage> actualRollbackRequestMessage
    @Shared CasualNWMessageImpl<CasualTransactionResourceRollbackReplyMessage> rollbackReplyMessage
    @Shared CasualNWMessageImpl<CasualTransactionResourceCommitRequestMessage> expectedCommitRequestMessage
    @Shared CasualNWMessageImpl<CasualTransactionResourceCommitRequestMessage> actualCommitRequestMessage
    @Shared CasualNWMessageImpl<CasualTransactionResourceCommitReplyMessage> commitReplyMessage
    @Shared CasualResourceManager transactionResources
    @Shared int resourceId = 42

    def setup()
    {
        networkConnection = Mock(NetworkConnection){
           getDomainId() >> domainOne
        }
        mcf = Mock(CasualManagedConnectionFactory)
        managedConnection = new CasualManagedConnection( mcf)
        managedConnection.networkConnection = networkConnection

        mcf.getResourceId() >> resourceId
        mcf.getAddress() >> domainOne
        mcf.getNetworkConnectionPoolName() >> 'foo'
        mcf.getNetworkConnectionPoolSize() >> 1
        mcf.getHostName() >> 'foo'
        mcf.getPortNumber() >> 2134

        instance = new CasualXAResource(managedConnection, mcf.getResourceId())

        xid1 = XID.of( "123".getBytes(StandardCharsets.UTF_8), "321".getBytes(StandardCharsets.UTF_8), 0 )
        xid2 = XID.of( "456".getBytes(StandardCharsets.UTF_8), "654".getBytes(StandardCharsets.UTF_8), 0 )

        transactionResources = CasualResourceManager.getInstance()

        initialiseExpectedRequests()
        initialiseReplies()
    }

    def cleanup()
    {
        transactionResources.remove( ResourceId.of(domainOne), xid1 )
        transactionResources.remove( ResourceId.of(domainOne), xid2 )
    }

    def 'an enlisted branch with no service calls still sends prepare to the remote resource'()
    {
        // scenario:
        // user app getConnection is fine but the domain goes down after the user has got the handle
        // thus, it would be enlisted in any active transaction even though the actual service call will fail
        // as only XA calls are allowed while a domain is going down - no new service calls
        when:
        instance.start(xid1, XAResource.TMNOFLAGS)
        instance.end(xid1, XAResource.TMSUCCESS)

        then:
        !instance.readOnly
        0 * networkConnection.request(_)

        when:
        instance.prepare(xid1)

        then:
        1 * networkConnection.request({ envelope ->
            envelope.message instanceof CasualTransactionResourcePrepareRequestMessage &&
                    envelope.message.xid == xid1
        }) >> CompletableFuture.completedFuture(createPrepareReplyMessage(xid1, XAReturnCode.XAER_INVAL))
        XAException error = thrown()
        error.errorCode == XAException.XAER_INVAL
    }

    def initialiseExpectedRequests()
    {
        expectedPrepareRequestMessage = createPrepareRequestMessage( xid1, Flag.of(XAFlags.TMNOFLAGS) )
        expectedRollbackRequestMessage = createRollbackRequestMessage( xid1, Flag.of( XAFlags.TMNOFLAGS ) )
        expectedCommitRequestMessage = createCommitRequestMessage( xid1, Flag.of( XAFlags.TMNOFLAGS ) )
    }

    CasualNWMessageImpl<CasualTransactionResourcePrepareRequestMessage> createPrepareRequestMessage(Xid xid, Flag<XAFlags> flags )
    {
        return CasualNWMessageImpl.of(null,
                CasualTransactionResourcePrepareRequestMessage.of(null,
                        xid,
                        mcf.getResourceId(),
                        flags) )
    }

    CasualNWMessageImpl<CasualTransactionResourceRollbackRequestMessage> createRollbackRequestMessage(Xid xid, Flag<XAFlags> flags )
    {
        return CasualNWMessageImpl.of(null,
                CasualTransactionResourceRollbackRequestMessage.of(null,
                        xid,
                        mcf.getResourceId(),
                        flags) )
    }

    CasualNWMessageImpl<CasualTransactionResourceCommitRequestMessage> createCommitRequestMessage(Xid xid, Flag<XAFlags> flags )
    {
        return CasualNWMessageImpl.of(null,
                CasualTransactionResourceCommitRequestMessage.of(null,
                        xid,
                        mcf.getResourceId(),
                        flags) )
    }

    def initialiseReplies()
    {
        prepareReplyMessage = createPrepareReplyMessage( xid1, XAReturnCode.XA_OK )
        rollbackReplyMessage = createRollbackReplyMessage( xid1, XAReturnCode.XA_OK )
        commitReplyMessage = createCommitReplyMessage( xid1, XAReturnCode.XA_OK )
    }

    CasualNWMessageImpl<CasualTransactionResourcePrepareReplyMessage> createPrepareReplyMessage(Xid xid, XAReturnCode returnCode )
    {
        CasualNWMessageImpl.of( null,
                CasualTransactionResourcePrepareReplyMessage.of( null,
                        xid,
                        mcf.getResourceId(),
                        returnCode
                )
        )
    }

    CasualNWMessageImpl<CasualTransactionResourceRollbackReplyMessage> createRollbackReplyMessage(Xid xid, XAReturnCode returnCode )
    {
        CasualNWMessageImpl.of( null,
                CasualTransactionResourceRollbackReplyMessage.of( null,
                        xid,
                        mcf.getResourceId(),
                        returnCode
                )
        )
    }

    CasualNWMessageImpl<CasualTransactionResourceCommitReplyMessage> createCommitReplyMessage(Xid xid, XAReturnCode returnCode )
    {
        CasualNWMessageImpl.of( null,
                CasualTransactionResourceCommitReplyMessage.of( null,
                        xid,
                        mcf.getResourceId(),
                        returnCode
                )
        )
    }


    def "GetCurrentXid is a null xid until start is called."()
    {
        expect:
        instance.getCurrentXid() == XID.NULL_XID
    }

    def "GetCurrentXid returns value given during start."()
    {
        when:
        transactionResources.remove( ResourceId.of(domainOne), xid1 )
        instance.start( xid1, 0 )

        then:
        instance.getCurrentXid() == xid1
    }

    def "GetCurrentXid returns null xid after end has been called."()
    {
        when:
        transactionResources.remove( ResourceId.of(domainOne), xid1 )
        instance.start( xid1, 0 )
        instance.end(xid1, XAFlags.TMSUCCESS.getValue())
        then:
        instance.getCurrentXid() == XID.NULL_XID
    }

    def "Start called with xid with already pending transaction throws XAException."()
    {
        setup:
        instance.start( xid1, 0 )

        when:
        instance.start( xid1, 0 )

        then:
        thrown XAException
    }

    @Unroll
    def "Start called with xid with already pending transaction though #flag throws no Exception."()
    {
        setup:
        instance.start( xid1, flag )

        when:
        instance.start( xid1, flag )

        then:
        noExceptionThrown()

        where:
        flag << [
            XAFlags.TMJOIN.getValue(),
            XAFlags.TMRESUME.getValue()
        ]

    }

    @Unroll
    def "End status resulting in no exception."()
    {
        when:
        instance.start( xid1, 0 )
        instance.end( xid1, status )

        then:
        noExceptionThrown()

        where:
        status << [
        XAResource.TMSUCCESS,
        XAResource.TMFAIL,
        XAResource.TMSUSPEND ]
    }

    @Unroll
    def "End status resulting in XAException."()
    {
        when:
        instance.start( xid1, 0)
        instance.end( xid1, status )

        then:
        thrown expectedException

        where:
        status || expectedException
        XAResource.TMENDRSCAN || XAException
        XAResource.TMJOIN || XAException
        XAResource.TMNOFLAGS || XAException
        XAResource.TMONEPHASE || XAException
        XAResource.TMRESUME || XAException
        XAResource.TMSTARTRSCAN || XAException

    }

   def 'start after end with TMSUSPEND does not throw'()
   {
      given:
      def startStatus = XAFlags.TMNOFLAGS
      def endStatus = XAFlags.TMSUSPEND
      def startAgainStatus = XAFlags.TMRESUME
      when:
      instance.start(xid1, startStatus.value)
      then:
      noExceptionThrown()
      when:
      instance.end(xid1, endStatus.value)
      then:
      noExceptionThrown()
      when:
      instance.start(xid1, startAgainStatus.value)
      then:
      noExceptionThrown()
   }

    def "Commit one phase false. returns ok."()
    {
        when:
        instance.commit( xid1, false )

        then:
        noExceptionThrown()
        1 * networkConnection.request( _ ) >> {
            CasualNWMessageImpl<CasualTransactionResourceCommitRequestMessage> input ->
                actualCommitRequestMessage = input
                return CompletableFuture.completedFuture(commitReplyMessage)
        }

        actualCommitRequestMessage.getMessage().getXid() == xid1
        actualCommitRequestMessage.getMessage().getFlags() == Flag.of( XAFlags.TMNOFLAGS )
    }

    def "Commit one phase true, returns ok."()
    {
        when:
        instance.commit( xid1, true )

        then:
        noExceptionThrown()
        1 * networkConnection.request( _ ) >> {
            CasualNWMessageImpl<CasualTransactionResourceCommitRequestMessage> input ->
                actualCommitRequestMessage = input
                return CompletableFuture.completedFuture(commitReplyMessage)
        }

        actualCommitRequestMessage.getMessage().getXid() == xid1
        actualCommitRequestMessage.getMessage().getFlags() == Flag.of( XAFlags.TMONEPHASE )
    }

    def "Commit returns read only."()
    {
        setup:
        commitReplyMessage = createCommitReplyMessage( xid1, XAReturnCode.XA_RDONLY )

        when:
        instance.commit( xid1, false )

        then:
        noExceptionThrown()
        1 * networkConnection.request( _ ) >> {
            CasualNWMessageImpl<CasualTransactionResourceCommitRequestMessage> input ->
                actualCommitRequestMessage = input
                return CompletableFuture.completedFuture(commitReplyMessage)
        }

        actualCommitRequestMessage.getMessage().getXid() == xid1
    }

    def "Commit returns fail, throws XAException."()
    {
        setup:
        commitReplyMessage = createCommitReplyMessage( xid1, XAReturnCode.XAER_RMFAIL )

        when:
        instance.commit( xid1, false )

        then:
        thrown XAException
        1 * networkConnection.request( _ ) >> {
            CasualNWMessageImpl<CasualTransactionResourceCommitRequestMessage> input ->
                actualCommitRequestMessage = input
                return CompletableFuture.completedFuture(commitReplyMessage)
        }

        actualCommitRequestMessage.getMessage().getXid() == xid1
    }


    def "Forget is not supported."()
    {
        when:
        instance.forget( xid1 )

        then:
        thrown UnsupportedOperationException
    }

    def "isSameRM"()
    {
       setup:
       def rmIdOne = 1
       Address firstAddress = Address.of('fnord', 1234)
       CasualManagedConnection casualManagedConnectionOne = Mock(CasualManagedConnection) {
           getPinnedDomainId() >> Optional.empty()
           getAddress() >> firstAddress
       }

       def rmIdTwo = 2
       Address secondAddress = Address.of('foo', 1234)
       CasualManagedConnection casualManagedConnectionTwo = Mock(CasualManagedConnection) {
           getPinnedDomainId() >> Optional.empty()
           getAddress() >> secondAddress
       }

       def rmIdThree = 3
       CasualManagedConnection casualManagedConnectionThree = Mock(CasualManagedConnection) {
           getPinnedDomainId() >> Optional.empty()
           getAddress() >> firstAddress
       }
       when:
       CasualXAResource xaResourceOne = new CasualXAResource(casualManagedConnectionOne, rmIdOne)
       CasualXAResource xaResourceTwo = new CasualXAResource(casualManagedConnectionTwo, rmIdTwo)
       CasualXAResource xaResourceThree = new CasualXAResource(casualManagedConnectionThree, rmIdThree)

       xaResourceOne.start(xid1, 0)
       xaResourceThree.start(xid2, 0)

       then:
       !xaResourceOne.isSameRM(xaResourceTwo)
       xaResourceOne.isSameRM(xaResourceThree)
       !xaResourceTwo.isSameRM(xaResourceThree)

       cleanup:
       transactionResources.remove(ResourceId.of(firstAddress), xid1)
       transactionResources.remove(ResourceId.of(firstAddress), xid2)
    }

    def "Prepare returns ok."()
    {
        when:
        int reply = instance.prepare( xid1 )

        then:
        reply == XAReturnCode.XA_OK.getId()

        1 * networkConnection.request( _ ) >> {
            CasualNWMessageImpl<CasualTransactionResourcePrepareRequestMessage> input ->
                actualPrepareRequestMessage = input
                return CompletableFuture.completedFuture(prepareReplyMessage)
        }

        actualPrepareRequestMessage.getMessage().getXid() == xid1
    }

    def "Prepare returns read only."()
    {
        setup:
        prepareReplyMessage = createPrepareReplyMessage( xid1, XAReturnCode.XA_RDONLY )

        when:
        int reply = instance.prepare( xid1 )

        then:
        reply == XAReturnCode.XA_RDONLY.getId()

        1 * networkConnection.request( _ ) >> {
            CasualNWMessageImpl<CasualTransactionResourcePrepareRequestMessage> input ->
                actualPrepareRequestMessage = input
               return CompletableFuture.completedFuture(prepareReplyMessage)
        }

        actualPrepareRequestMessage.getMessage().getXid() == xid1
    }

    def "Prepare returns fail, throws XAException."()
    {
        setup:
        prepareReplyMessage = createPrepareReplyMessage( xid1, XAReturnCode.XAER_RMFAIL )

        when:
        instance.prepare( xid1 )

        then:
        thrown XAException

        1 * networkConnection.request( _ ) >> {
            CasualNWMessageImpl<CasualTransactionResourcePrepareRequestMessage> input ->
                actualPrepareRequestMessage = input
                return CompletableFuture.completedFuture(prepareReplyMessage)
        }

        actualPrepareRequestMessage.getMessage().getXid() == xid1
    }

    def "recover is returns empty array."()
    {
        when:
        def result = instance.recover( 0 )

        then:
        result.size() == 0
    }

    def "Rollback returns ok."()
    {
        when:
        instance.rollback( xid1 )

        then:
        noExceptionThrown()
        1 * networkConnection.request( _ ) >> {
            CasualNWMessageImpl<CasualTransactionResourceRollbackRequestMessage> input ->
                actualRollbackRequestMessage = input
                return CompletableFuture.completedFuture(rollbackReplyMessage)
        }

        actualRollbackRequestMessage.getMessage().getXid() == xid1
    }

    def "Rollback returns read only."()
    {
        setup:
        rollbackReplyMessage = createRollbackReplyMessage( xid1, XAReturnCode.XA_RDONLY )

        when:
        instance.rollback( xid1 )

        then:
        noExceptionThrown()
        1 * networkConnection.request( _ ) >> {
            CasualNWMessageImpl<CasualTransactionResourceRollbackRequestMessage> input ->
                actualRollbackRequestMessage = input
                return CompletableFuture.completedFuture(rollbackReplyMessage)
        }

        actualRollbackRequestMessage.getMessage().getXid() == xid1
    }

    def "Rollback returns fail, throws XAException."()
    {
        setup:
        rollbackReplyMessage = createRollbackReplyMessage( xid1, XAReturnCode.XAER_RMFAIL )

        when:
        instance.rollback( xid1 )

        then:
        thrown XAException
        1 * networkConnection.request( _ ) >> {
            CasualNWMessageImpl<CasualTransactionResourceRollbackRequestMessage> input ->
                actualRollbackRequestMessage = input
                return CompletableFuture.completedFuture(rollbackReplyMessage)
        }

        actualRollbackRequestMessage.getMessage().getXid() == xid1
    }

    def "getTransactionTimeout when not set returns default value."()
    {
        expect:
        instance.getTransactionTimeout() == 0
    }

    def "SetTransactionTimeout is allowed, returns true and does change value returned by getTransactionTimeout."()
    {
        setup:
        int defaultTimeout = instance.getTransactionTimeout()
        int timeout = 10

        when:
        boolean res = instance.setTransactionTimeout( timeout )

        then:
        res == true
        instance.getTransactionTimeout() == timeout
        instance.getTransactionTimeout() != defaultTimeout
    }

    def 'end keeps xid pending in CasualResourceManager until 2PC commit completes'()
    {
        given:
        ResourceId rmId = ResourceId.of(domainOne)

        when:
        instance.start(xid1, XAResource.TMNOFLAGS)
        instance.end(xid1, XAResource.TMSUCCESS)

        then:
        instance.getCurrentXid() == XID.NULL_XID
        transactionResources.isPending(rmId, xid1)

        when: 'duplicate start without TMJOIN/TMRESUME while ended before 2PC completes'
        instance.start(xid1, XAResource.TMNOFLAGS)

        then:
        XAException duplicate = thrown()
        duplicate.errorCode == XAException.XAER_DUPID

        when: 'prepare returns XA_OK, transaction remains pending until commit'
        int prepareResult = instance.prepare(xid1)

        then:
        1 * networkConnection.request(_) >> CompletableFuture.completedFuture(prepareReplyMessage)
        prepareResult == XAReturnCode.XA_OK.getId()
        transactionResources.isPending(rmId, xid1)

        when: 'phase 2 commit completes'
        instance.commit(xid1, false)

        then:
        1 * networkConnection.request(_) >> CompletableFuture.completedFuture(commitReplyMessage)
        !transactionResources.isPending(rmId, xid1)
    }

    def 'one-phase commit removes xid from CasualResourceManager'()
    {
        given:
        ResourceId rmId = ResourceId.of(domainOne)

        when:
        instance.start(xid1, XAResource.TMNOFLAGS)
        instance.end(xid1, XAResource.TMSUCCESS)

        then:
        transactionResources.isPending(rmId, xid1)

        when:
        instance.commit(xid1, true)

        then:
        1 * networkConnection.request(_) >> CompletableFuture.completedFuture(commitReplyMessage)
        !transactionResources.isPending(rmId, xid1)
    }

    def 'commit removes xid from CasualResourceManager even when commit fails'()
    {
        given:
        ResourceId rmId = ResourceId.of(domainOne)

        when:
        instance.start(xid1, XAResource.TMNOFLAGS)
        instance.end(xid1, XAResource.TMSUCCESS)

        then:
        transactionResources.isPending(rmId, xid1)

        when:
        instance.commit(xid1, false)

        then:
        1 * networkConnection.request(_) >> CompletableFuture.completedFuture(createCommitReplyMessage(xid1, XAReturnCode.XAER_RMFAIL))
        thrown(XAException)
        !transactionResources.isPending(rmId, xid1)
    }

    def 'prepare removes xid from CasualResourceManager when marked readOnly locally'()
    {
        given:
        ResourceId rmId = ResourceId.of(domainOne)

        when:
        instance.start(xid1, XAResource.TMNOFLAGS)
        instance.setReadOnly()
        instance.end(xid1, XAResource.TMSUCCESS)

        then:
        transactionResources.isPending(rmId, xid1)

        when:
        int result = instance.prepare(xid1)

        then:
        0 * networkConnection.request(_)
        result == XAResource.XA_RDONLY
        !transactionResources.isPending(rmId, xid1)
    }

    def 'prepare returning XA_RDONLY removes xid from CasualResourceManager'()
    {
        given:
        ResourceId rmId = ResourceId.of(domainOne)

        when:
        instance.start(xid1, XAResource.TMNOFLAGS)
        instance.end(xid1, XAResource.TMSUCCESS)

        then:
        transactionResources.isPending(rmId, xid1)

        when:
        int result = instance.prepare(xid1)

        then:
        1 * networkConnection.request(_) >> CompletableFuture.completedFuture(createPrepareReplyMessage(xid1, XAReturnCode.XA_RDONLY))
        result == XAReturnCode.XA_RDONLY.getId()
        !transactionResources.isPending(rmId, xid1)
    }

    @Unroll
    def 'prepare returning terminal code #returnCode removes xid from CasualResourceManager'()
    {
        given:
        ResourceId rmId = ResourceId.of(domainOne)

        when:
        instance.start(xid1, XAResource.TMNOFLAGS)
        instance.end(xid1, XAResource.TMSUCCESS)

        then:
        transactionResources.isPending(rmId, xid1)

        when:
        instance.prepare(xid1)

        then:
        1 * networkConnection.request(_) >> CompletableFuture.completedFuture(createPrepareReplyMessage(xid1, returnCode))
        XAException ex = thrown()
        ex.errorCode == returnCode.getId()
        !transactionResources.isPending(rmId, xid1)

        where:
        returnCode << [
                XAReturnCode.XA_RBROLLBACK,
                XAReturnCode.XA_RBTIMEOUT,
                XAReturnCode.XA_RBTRANSIENT,
                XAReturnCode.XAER_NOTA
        ]
    }

    @Unroll
    def 'prepare returning non-terminal error #returnCode keeps xid pending until rollback completes'()
    {
        given:
        ResourceId rmId = ResourceId.of(domainOne)

        when:
        instance.start(xid1, XAResource.TMNOFLAGS)
        instance.end(xid1, XAResource.TMSUCCESS)

        then:
        transactionResources.isPending(rmId, xid1)

        when:
        instance.prepare(xid1)

        then:
        1 * networkConnection.request(_) >> CompletableFuture.completedFuture(createPrepareReplyMessage(xid1, returnCode))
        XAException ex = thrown()
        ex.errorCode == returnCode.getId()
        transactionResources.isPending(rmId, xid1)

        when:
        instance.rollback(xid1)

        then:
        1 * networkConnection.request(_) >> CompletableFuture.completedFuture(rollbackReplyMessage)
        !transactionResources.isPending(rmId, xid1)

        where:
        returnCode << [
                XAReturnCode.XAER_INVAL,
                XAReturnCode.XAER_PROTO,
                XAReturnCode.XAER_RMERR,
                XAReturnCode.XAER_RMFAIL
        ]
    }

    def 'rollback removes xid from CasualResourceManager even when rollback fails'()
    {
        given:
        ResourceId rmId = ResourceId.of(domainOne)

        when:
        instance.start(xid1, XAResource.TMNOFLAGS)
        instance.end(xid1, XAResource.TMSUCCESS)

        then:
        transactionResources.isPending(rmId, xid1)

        when:
        instance.rollback(xid1)

        then:
        1 * networkConnection.request(_) >> CompletableFuture.completedFuture(createRollbackReplyMessage(xid1, XAReturnCode.XAER_RMFAIL))
        thrown(XAException)
        !transactionResources.isPending(rmId, xid1)
    }

}
