/*
 * Copyright (c) 2017 - 2026, The casual project. All rights reserved.
 *
 * This software is licensed under the MIT license, https://opensource.org/licenses/MIT
 */

package se.laz.casual.network.inbound;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.ServerChannel;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.logging.LoggingHandler;
import se.laz.casual.network.CasualNWMessageDecoder;
import se.laz.casual.network.CasualNWMessageEncoder;
import se.laz.casual.network.InboundDeactivatedContext;
import se.laz.casual.network.InboundTopologyUpdateContext;
import se.laz.casual.network.LogLevelProvider;

import java.net.InetSocketAddress;
import java.util.logging.Logger;

/**
 * Inbound casual server
 */
public final class CasualServer
{
    private static final Logger log = Logger.getLogger(CasualServer.class.getName());
    private static final String LOG_HANDLER_NAME = "logHandler";
    private static final int SINGLE_THREAD = 1;
    private final Channel channel;

    public CasualServer(Channel channel)
    {
        this.channel = channel;
    }

    public static CasualServer of(final ConnectionInformation ci)
    {
        Channel c = init(ci);
        return new CasualServer(c);
    }

    private static Channel init(ConnectionInformation ci)
    {
        boolean useEpoll = ci.isUseEpoll();
        // accept
        EventLoopGroup bossGroup = useEpoll ? new EpollEventLoopGroup(SINGLE_THREAD) : new NioEventLoopGroup(SINGLE_THREAD);
        // client work
        EventLoopGroup workerGroup = useEpoll ? new EpollEventLoopGroup() : new NioEventLoopGroup();
        Class<? extends ServerChannel> channelClass = useEpoll ? EpollServerSocketChannel.class : NioServerSocketChannel.class;
        ExceptionHandler exceptionHandler = ExceptionHandler.of(ci.getInboundTransactionRegistry());
        ServerBootstrap b = new ServerBootstrap()
            .group(bossGroup, workerGroup)
            .channel(channelClass)
            .childHandler(new ChannelInitializer<SocketChannel>()
            {
                @Override
                protected void initChannel(SocketChannel ch)
                {
                    ProtocolVersionValueHolder protocolVersionValueHolder = ProtocolVersionValueHolder.of();
                    CasualMessageHandler messageHandler = CasualMessageHandler.of(ci.getFactory(), ci.getXaTerminator(), ci.getWorkManager(), ci.getInboundTransactionRegistry(), protocolVersionValueHolder);
                    ch.pipeline().addLast(CasualNWMessageDecoder.of(protocolVersionValueHolder), CasualNWMessageEncoder.of(), messageHandler, exceptionHandler);
                    ch.closeFuture().addListener(f -> {
                        InboundDeactivatedContext.remove(ch);
                        InboundTopologyUpdateContext.remove(ch);
                        ci.getInboundTransactionRegistry().remove(ch.id());
                    });
                    if(ci.isLogHandlerEnabled())
                    {
                        ch.pipeline().addFirst(LOG_HANDLER_NAME, new LoggingHandler(LogLevelProvider.INBOUND_LOGGING_LEVEL));
                        log.info(() -> "inbound network log handler enabled, using netty logging level: " + LogLevelProvider.INBOUND_LOGGING_LEVEL);
                    }
                }
            }).childOption(ChannelOption.SO_KEEPALIVE, true);
        return b.bind(new InetSocketAddress(ci.getPort())).syncUninterruptibly().channel();
    }

    public boolean isActive( )
    {
        if( this.channel != null )
        {
            return this.channel.isActive();
        }
        return false;
    }

    public void close()
    {
        log.info(() -> "closing server");
        channel.close().syncUninterruptibly();
        channel.eventLoop().shutdownGracefully().syncUninterruptibly();
        log.info(() -> "server closed");
    }

}
