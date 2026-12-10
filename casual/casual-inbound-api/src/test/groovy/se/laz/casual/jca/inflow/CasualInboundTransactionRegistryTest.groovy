/*
 * Copyright (c) 2025 - 2026, The casual project. All rights reserved.
 *
 * This software is licensed under the MIT license, https://opensource.org/licenses/MIT
 */

package se.laz.casual.jca.inflow

import io.netty.channel.ChannelId
import io.netty.channel.DefaultChannelId
import se.laz.casual.api.xa.XID
import spock.lang.Specification

import javax.transaction.xa.Xid
import java.nio.charset.StandardCharsets
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

class CasualInboundTransactionRegistryTest extends Specification
{
   CasualInboundTransactionRegistry instance

   def setup()
   {
      instance = new CasualInboundTransactionRegistry()
   }

   def 'add, remove, pending test'()
   {
      given:
      byte[] gtridData = (0..XID.MAX_XID_DATA_SIZE/2 -1) as byte[]
      byte[] bqualData = (0..XID.MAX_XID_DATA_SIZE/2 -1) as byte[]
      def formatTypeOne = 42L
      def formatTypeTwo = 99L
      ChannelId idOne = Mock(ChannelId)
      Xid xidOne = XID.of(gtridData, bqualData, formatTypeOne)
      XidKey keyOne = XidKey.of(xidOne)
      ChannelId idTwo = Mock(ChannelId)
      Xid xidTwo = XID.of(gtridData, bqualData, formatTypeTwo)
      XidKey keyTwo = XidKey.of(xidTwo)
      expect:
      instance.getPendingTransactionCount() == 0
      when:
      instance.add(idOne, keyOne)
      instance.add(idOne, keyTwo)
      instance.add(idOne, keyOne)
      then:
      instance.getPendingTransactionCount() == 2
      instance.hasPending()
      when:
      instance.remove(idOne, keyOne)
      then:
      instance.getPendingTransactionCount() == 1
      instance.hasPending()
      when:
      instance.remove(idOne, keyTwo)
      then:
      !instance.hasPending()
      instance.getPendingTransactionCount() == 0
      when:
      instance.add(idOne, keyOne)
      instance.add(idTwo, keyTwo)
      instance.add(idTwo, keyOne)
      then:
      instance.getPendingTransactionCount() == 3
      instance.hasPending()
      when:
      instance.remove(idOne)
      then:
      instance.getPendingTransactionCount() == 2
      instance.hasPending()
      when:
      instance.remove(idTwo)
      then:
      !instance.hasPending()
      instance.getPendingTransactionCount() == 0
   }

   def 'concurrent add and remove on the same channel never loses newly added entry'()
   {
      given: 'one channel and two distinct transactions to race remove(initialKey) against add(addedKey)'
      ChannelId channelId = DefaultChannelId.newInstance()
      XidKey initialKey = XidKey.of(XID.of('gtrid-1'.getBytes(StandardCharsets.UTF_8), 'bqual-1'.getBytes(StandardCharsets.UTF_8), 42L))
      XidKey addedKey = XidKey.of(XID.of('gtrid-2'.getBytes(StandardCharsets.UTF_8), 'bqual-2'.getBytes(StandardCharsets.UTF_8), 99L))
      int rounds = 5000
      CyclicBarrier startRound = new CyclicBarrier(3)
      CyclicBarrier endRound = new CyclicBarrier(3)
      ExecutorService executor = Executors.newFixedThreadPool(2)
      int lostAdditions = 0

      // Worker 1 removes initialKey (emptying the channel's set) while Worker 2 adds addedKey.
      Future<?> remover = executor.submit({
         rounds.times {
            startRound.await(5, TimeUnit.SECONDS)
            instance.remove(channelId, initialKey)
            endRound.await(5, TimeUnit.SECONDS)
         }
      })
      Future<?> adder = executor.submit({
         rounds.times {
            startRound.await(5, TimeUnit.SECONDS)
            instance.add(channelId, addedKey)
            endRound.await(5, TimeUnit.SECONDS)
         }
      })

      when: 'each round seeds initialKey, races remove(initialKey) vs add(addedKey), then removes addedKey'
      try
      {
         rounds.times {
            instance.add(channelId, initialKey)
            startRound.await(5, TimeUnit.SECONDS)
            endRound.await(5, TimeUnit.SECONDS)
            if (!instance.hasPending() || instance.getPendingTransactionCount() != 1)
            {
               lostAdditions++
            }
            instance.remove(channelId, addedKey)
         }
         remover.get(5, TimeUnit.SECONDS)
         adder.get(5, TimeUnit.SECONDS)
      }
      finally
      {
         executor.shutdownNow()
      }

      then: 'addedKey was never lost to a detached set and the registry ends empty'
      lostAdditions == 0
      !instance.hasPending()
      instance.getPendingTransactionCount() == 0
   }
}
