/*
 * Copyright (c) 2017 - 2026, The casual project. All rights reserved.
 *
 * This software is licensed under the MIT license, https://opensource.org/licenses/MIT
 */

package se.laz.casual.jca;

import se.laz.casual.api.flags.Flag;
import se.laz.casual.api.flags.XAFlags;
import se.laz.casual.api.network.protocol.messages.CasualNWMessage;
import se.laz.casual.api.util.PrettyPrinter;
import se.laz.casual.api.xa.XAReturnCode;
import se.laz.casual.api.xa.XID;
import se.laz.casual.network.protocol.messages.CasualNWMessageImpl;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackRequestMessage;

import javax.transaction.xa.XAException;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;

public class CasualXAResource implements XAResource
{
    private static final Logger LOG = Logger.getLogger(CasualXAResource.class.getName());
    private static final Xid[] NO_XIDS = {};
    private final CasualManagedConnection casualManagedConnection;
    private final int resourceManagerId;
    private Xid currentXid = XID.NULL_XID;
    private boolean readOnly = false;

    public CasualXAResource(final CasualManagedConnection connection, int resourceManagerId)
    {
        casualManagedConnection = connection;
        this.resourceManagerId = resourceManagerId;
    }

    public Xid getCurrentXid()
    {
        return currentXid;
    }

    @Override
    public void commit(Xid xid, boolean onePhaseCommit) throws XAException
    {
        Flag<XAFlags> flags = Flag.of(XAFlags.TMNOFLAGS);
        if (onePhaseCommit)
        {
            flags = Flag.of(XAFlags.TMONEPHASE);
        }
        LOG.finest(() -> String.format("trying to commit, xid: %s ( %s ) onePhase?%b", PrettyPrinter.casualStringify(xid), xid, onePhaseCommit));
        try
        {
            CasualTransactionResourceCommitRequestMessage commitRequest =
                CasualTransactionResourceCommitRequestMessage.of(UUID.randomUUID(), xid, resourceManagerId, flags);
            CasualNWMessage<CasualTransactionResourceCommitRequestMessage> requestEnvelope = CasualNWMessageImpl.of(UUID.randomUUID(), commitRequest);
            CompletableFuture<CasualNWMessage<CasualTransactionResourceCommitReplyMessage>> replyEnvelopeFuture = casualManagedConnection.getNetworkConnection().request(requestEnvelope);

            CasualNWMessage<CasualTransactionResourceCommitReplyMessage> replyEnvelope = replyEnvelopeFuture.join();
            CasualTransactionResourceCommitReplyMessage replyMsg = replyEnvelope.getMessage();
            throwWhenTransactionErrorCode(replyMsg.getTransactionReturnCode());
            LOG.finest(() -> String.format("commited, xid: %s ( %s )", PrettyPrinter.casualStringify(xid), xid));
        }
        finally
        {
            CasualResourceManager.getInstance().remove(ResourceId.of(casualManagedConnection), xid);
        }
    }

    /**
     * Ends the work performed on behalf of a transaction branch.
     *
     * <p>This disassociates the connection from {@code xid} while keeping the branch registered
     * as pending in {@link CasualResourceManager} until two-phase commit completes.
     *
     * @param xid transaction id
     * @param flag {@code TMSUCCESS}, {@code TMFAIL}, or {@code TMSUSPEND}
     * @throws XAException if {@code flag} is not supported
     */
    @Override
    // java:S1301 - opinionated and, in this case - wrong
    @SuppressWarnings("java:S1301")
    public void end(Xid xid, int flag) throws XAException
    {
        LOG.finest(()-> String.format("end, xid: %s (%s) flag: %d, %s ", PrettyPrinter.casualStringify(xid), xid, flag, XAFlags.unmarshall(flag)));
        disassociate();
        XAFlags f = XAFlags.unmarshall(flag);
        switch(f)
        {
            case TMSUCCESS, TMFAIL, TMSUSPEND:
                break;
            default:
                LOG.finest(()->"throwing XAException.XAER_RMFAIL");
                throw new XAException(XAException.XAER_RMFAIL);
        }
    }

    /**
     * Removes the records for a heuristically completed
     * transaction
     *
     * @param xid - ID of heuristically complete transaction
     * @throws XAException - Possible exception values are XAER_RMERR, XAER_RMFAIL, XAER_NOTA, XAER_INVAL, or XAER_PROTO.
     */
    @Override
    public void forget(Xid xid) throws XAException
    {
        throw new UnsupportedOperationException("Not implemented");
    }

    @Override
    public int getTransactionTimeout() throws XAException
    {
        return casualManagedConnection.getTransactionTimeout();
    }

    @Override
    public boolean isSameRM(XAResource xaResource) throws XAException
    {
        if (xaResource instanceof CasualXAResource casualXAResource)
        {
            return ResourceId.of(casualXAResource.casualManagedConnection)
                    .equals(ResourceId.of(casualManagedConnection));
        }
        return false;
    }

    @Override
    public int prepare(Xid xid) throws XAException
    {
        if (isReadOnly())
        {
            CasualResourceManager.getInstance().remove(ResourceId.of(casualManagedConnection), xid);
            return XAResource.XA_RDONLY;
        }
        LOG.finest(() -> String.format("trying to prepare, xid: %s ( %s )", PrettyPrinter.casualStringify(xid), xid));
        Flag<XAFlags> flags = Flag.of(XAFlags.TMNOFLAGS);
        CasualTransactionResourcePrepareRequestMessage prepareRequest = CasualTransactionResourcePrepareRequestMessage.of(UUID.randomUUID(), xid, resourceManagerId, flags);
        CasualNWMessage<CasualTransactionResourcePrepareRequestMessage> requestEnvelope = CasualNWMessageImpl.of(UUID.randomUUID(), prepareRequest);
        CompletableFuture<CasualNWMessage<CasualTransactionResourcePrepareReplyMessage>> replyEnvelopeFuture = casualManagedConnection.getNetworkConnection().request(requestEnvelope);

        CasualNWMessage<CasualTransactionResourcePrepareReplyMessage> replyEnvelope = replyEnvelopeFuture.join();
        CasualTransactionResourcePrepareReplyMessage replyMsg = replyEnvelope.getMessage();
        XAReturnCode returnCode = replyMsg.getTransactionReturnCode();
        if (isTerminalPrepareReturnCode(returnCode))
        {
            CasualResourceManager.getInstance().remove(ResourceId.of(casualManagedConnection), xid);
        }
        throwWhenTransactionErrorCode(returnCode);
        LOG.finest(() -> String.format("prepared, xid: %s ( %s ), XA_RDONLY: %b", PrettyPrinter.casualStringify(xid), xid, XAReturnCode.XA_RDONLY == returnCode));
        return returnCode.getId();
    }

    @Override
    public Xid[] recover(int i) throws XAException
    {
        return NO_XIDS;
    }

    @Override
    public void rollback(Xid xid) throws XAException
    {
        LOG.finest(() -> String.format("trying to rollback, xid: %s ( %s )", PrettyPrinter.casualStringify(xid), xid));
        try
        {
            Flag<XAFlags> flags = Flag.of(XAFlags.TMNOFLAGS);
            CasualTransactionResourceRollbackRequestMessage request =
                    CasualTransactionResourceRollbackRequestMessage.of(UUID.randomUUID(), xid, resourceManagerId, flags);
            CasualNWMessage<CasualTransactionResourceRollbackRequestMessage> requestEnvelope = CasualNWMessageImpl.of(UUID.randomUUID(), request);
            CompletableFuture<CasualNWMessage<CasualTransactionResourceRollbackReplyMessage>> replyEnvelopeFuture = casualManagedConnection.getNetworkConnection().request(requestEnvelope);

            CasualNWMessage<CasualTransactionResourceRollbackReplyMessage> replyEnvelope = replyEnvelopeFuture.join();
            CasualTransactionResourceRollbackReplyMessage replyMsg = replyEnvelope.getMessage();
            throwWhenTransactionErrorCode(replyMsg.getTransactionReturnCode());
            LOG.finest(() ->  String.format("rolled, xid: %s ( %s )", PrettyPrinter.casualStringify(xid), xid));
        }
        finally
        {
            CasualResourceManager.getInstance().remove(ResourceId.of(casualManagedConnection), xid);
        }
    }

    @Override
    public boolean setTransactionTimeout(int i) throws XAException
    {
        casualManagedConnection.setTransactionTimeout(i);
        return true;
    }

    @Override
    public void start(Xid xid, int i) throws XAException
    {
        LOG.finest(()-> String.format("start, xid: %s (%s) flag: %d, %s ", PrettyPrinter.casualStringify(xid), xid, i, XAFlags.unmarshall(i)));
        readOnly = false;
        ResourceId rmId = ResourceId.of(casualManagedConnection);
        if(!(XAFlags.TMJOIN.getValue() == i || XAFlags.TMRESUME.getValue() == i) &&
            CasualResourceManager.getInstance().isPending(rmId, xid))
        {
            LOG.finest(()->"throwing XAException.XAER_DUPID");
            throw new XAException(XAException.XAER_DUPID);
        }
        associate(xid);
        if(!CasualResourceManager.getInstance().isPending(rmId, currentXid))
        {
            CasualResourceManager.getInstance().put(rmId, currentXid);
        }
    }

    @Override
    public String toString()
    {
        return "CasualXAResource{" +
            "currentXid=" + currentXid +
            '}';
    }

    private void associate(Xid xid)
    {
        currentXid = xid;
    }

    public void disassociate()
    {
        currentXid = XID.NULL_XID;
    }

    public void setReadOnly()
    {
        readOnly = true;
    }

    public boolean isReadOnly()
    {
        return readOnly;
    }

    /**
     * Returns whether an {@code xa_prepare} return code ends the branch without phase 2.
     *
     * <p>Per the X/Open XA specification, {@code XA_RDONLY} and {@code XA_RB*}
     * ({@code XA_RBBASE..XA_RBEND}) transition the branch directly to non-existent so the
     * transaction manager omits phase-2 {@code commit}/{@code rollback}. {@code XAER_NOTA}
     * indicates the RM has no record of the branch, and transaction managers (such as Narayana)
     * likewise skip phase-2 {@code rollback}. Other codes ({@code XA_OK}, {@code XAER_INVAL},
     * {@code XAER_PROTO}, {@code XAER_RMERR}, {@code XAER_RMFAIL}) still proceed to phase 2.
     *
     * @param returnCode the prepare return code from the remote resource manager
     * @return {@code true} if no phase-2 {@code commit} or {@code rollback} will follow
     */
    private static boolean isTerminalPrepareReturnCode(XAReturnCode returnCode)
    {
        int code = returnCode.getId();
        return returnCode == XAReturnCode.XA_RDONLY
                || returnCode == XAReturnCode.XAER_NOTA
                || (code >= XAException.XA_RBBASE && code <= XAException.XA_RBEND);
    }

    // java:S1301 - opinionated and, in this case - wrong
    @SuppressWarnings("java:S1301")
    private void throwWhenTransactionErrorCode(final XAReturnCode transactionReturnCode) throws XAException
    {
        switch( transactionReturnCode )
        {
            case XA_OK, XA_RDONLY:
                break;
            default:
                LOG.finest(()->"throwing XAException for XAReturnCode: " + transactionReturnCode);
                throw new XAException( transactionReturnCode.getId());
        }
    }


}
