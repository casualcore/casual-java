# Changelog
This is the changelog for *casual java* and all changes are listed in this document.

## [3.8.7] - 2026-12-15

### fix: issue with startup mode in config file [#245](https://github.com/casualcore/casual-java/issues/245) ([#249](https://github.com/casualcore/casual-java/issues/249))
- Replace Mode enum with string, to remove dependency on gson specific
annotations for marshalling.

## [3.8.6] - 2026-12-15

### feat: bump netty and gson versions ([#248](https://github.com/casualcore/casual-java/issues/248))
* netty bumped to 4.1.142.Final 
* gson bumped to 2.15.0

## [3.8.5] - 2026-12-15

### fix: casual inbound transaction registry detached set race ([#247](https://github.com/casualcore/casual-java/issues/247))
Before:
* concurrent `add()` and `remove()` on the same channel in
`CasualInboundTransactionRegistry`
could insert an XID into a detached set after `remove()` deleted the
emptied entry
* clean peer disconnects (TCP `FIN`) on `CasualServer` and
`ReverseInboundServerImpl`, as well
as `ReverseInboundServerImpl.deactivate()`, did not clear
`CasualInboundTransactionRegistry`,
      which could leave orphaned entries and stall graceful shutdown

The fix updates `CasualInboundTransactionRegistry.add()` to use atomic
`Map.compute()` and
ensures `CasualServer` and `ReverseInboundServerImpl` unconditionally
clean up inbound contexts
and `CasualInboundTransactionRegistry` when a channel closes.

## [3.8.4] - 2026-12-08

### fix: outbound issueAsyncCall ([#244](https://github.com/casualcore/casual-java/issues/244))
Before:
*  an exception in the lambda would have resulted in a hung thread
* the wrong execution was used when a parent(inbound) execution was
available

The solution now fixes that in a clean way.

Fixes issue [#238](https://github.com/casualcore/casual-java/issues/238)

## [3.8.3] - 2026-12-03

### fix: unregister destroyed CasualManagedConnection listeners from ErrorInformer ([#243](https://github.com/casualcore/casual-java/issues/243))
`ErrorInformer` previously stored disconnect listeners in an `ArrayList`
with no removal path.
Under JCA pool churn (idle eviction or connection recycling on
long-lived physical connections),
destroyed `CasualManagedConnection` instances remained strongly
referenced in `ErrorInformer` until the underlying Netty channel closed.

This change switches `ErrorInformer`'s listener collection to a `Set`
(`ConcurrentHashMap.newKeySet()`,
guarded with `informed` under `lock`) and adds
`removeListener(NetworkListener)` across `ErrorInformer`,
`NettyNetworkConnection`, and `ReferenceCountedNetworkConnection`.

`CasualManagedConnection.closeNetworkConnection()` now unregisters
itself before closing the reference-counted network connection, and
`casualNotAvailable()` delegates to `closeNetworkConnection()` so
cleanup runs under `networkConnectionLock`.

## [3.8.2] - 2026-12-01

### fix: retain outbound XIDs in CasualResourceManager until 2PC completes ([#242](https://github.com/casualcore/casual-java/issues/242))
Keep outbound transaction branches registered in `CasualResourceManager`
until two-phase commit completes, rather than removing them during
`CasualXAResource.end()`.

Previously, `CasualXAResource.end()` both disassociated `currentXid` and
removed the XID from `CasualResourceManager`.
 
Because `end()` runs before `prepare()`, `commit()`, or `rollback()`,
`CasualResourceManager.hasPending()` and `getPendingTransactionCount()`
dropped to zero while phase-2 protocol messages were still in flight.
During graceful shutdown, the drain barrier could conclude no outbound
work remained and begin tearing down connections prematurely.

`CasualXAResource.end()` now only disassociates `currentXid` and
validates the XA flag. Removal from `CasualResourceManager` now matches
the inbound transaction registry lifecycle and the X/Open XA
specification:

- `prepare()` removes the XID on terminal outcomes where the transaction
manager skips phase 2: local `isReadOnly()`, `XA_RDONLY`, `XA_RB*`
(`XA_RBBASE..XA_RBEND`), and `XAER_NOTA`. For `XA_OK` and non-terminal
error codes (`XAER_INVAL`, `XAER_PROTO`, `XAER_RMERR`, `XAER_RMFAIL`),
the XID stays pending until
    phase 2 runs.
    
- `commit()` and `rollback()` always remove the XID in a `finally` block
so pending entries are cleared on both normal and error completion
paths.

Updated existing tests in `CasualManagedConnectionTest` and
`CasualXAResourceReverseOutboundTest` (including replacing
`XID.NULL_XID` with a non-null `XID` and removing redundant
`CasualResourceManager` cleanup), and added unit tests in
`CasualXAResourceTest` covering `end()`, 2PC/1PC commit, rollback, local
read-only, terminal prepare codes, and non-terminal prepare errors.

## [3.8.1] - 2026-11-25

### fix: reverse outbound ([#241](https://github.com/casualcore/casual-java/issues/241))
Fixes several reverse outbound edge cases in `casual-jca` and
`casual-network`:

**XA resource manager identity (`ResourceId`)**
Introduces an immutable `ResourceId` that uses the pinned `DomainId` for
reverse outbound connections and `Address` for normal outbound
connections.
`CasualXAResource` and `CasualResourceManager` now key on `ResourceId`,
preventing distinct reverse inbound peers on the same pool from aliasing
in `isSameRM()` or pending-XID tracking.

**Pin on managed connection creation**
`CasualManagedConnectionFactory.createManagedConnection()` now pins
reverse outbound connections immediately via `pinIfRequested()`.
This ensures the remote `DomainId` is set before JCA enlists the
`XAResource`.

**Reverse pool lookup**
Splits `NetworkPoolHandler` into explicit `getOrCreate(...)` (normal
outbound) and `getReverse(...)` (reverse outbound) methods.
Reverse lookups no longer route through normal-pool creation or pass
dummy address and pool-size values.

**Managed connection factory equality and background validation**
Includes `networkConnectionPoolName` and `networkConnectionPoolSize` in
`CasualManagedConnectionFactory.equals()` and `hashCode()`.
Adds a non-creating `CasualManagedConnection.isValid()` for
`getInvalidConnections()`, and moves `getNetworkConnection()`'s return
inside `networkConnectionLock`.

**Disconnect-before-registration race**
Tracks `informed` in `ErrorInformer` and notifies listeners outside
`lock` to prevent lock-ordering deadlocks.
`NetworkConnectionPool.addConnectionForReversePool()` now adds the
connection before registering the close listener, so an already-closed
reverse connection is removed immediately.

**Tests and docs**
Adds unit tests for each fix, cleans up leaked XIDs in
`CasualXAResourceTest`, and fixes minor typos in `reverse-outbound.md`.

## [3.8.0] - 2026-11-18

### feat: jdk21 ([#234](https://github.com/casualcore/casual-java/issues/234))
This change upgrades the minimum Java version from 17 to 21.
Applications using this release must run on Java 21 or later.

The change:

- Configures Java 21 source and target compatibility.
- Updates SonarQube analysis to Java 21.
- Upgrades the Gradle wrapper to 9.9.1.
- Upgrades Groovy, Spock, and Byte Buddy to Java 21-compatible versions.
- Handles the additional Java 21 compiler warnings while preserving the
existing serialization contracts required for call-by-value
compatibility.
- Fixes an incorrect nested generic type in CasualMessageHandlerTest.

The complete build passes when Gradle is launched with both JDK 21 and
JDK 25.

## [3.7.4] - 2026-11-13

### fix: outbound set protocol version and domain id when decoding domain connect reply ([#231](https://github.com/casualcore/casual-java/issues/231))
Casual supports unsolicited topology-change and domain-disconnect
messages that do not originate from an outbound request. A peer can
therefore send a domain-connect reply immediately followed by either
message.

Previously, the Netty event loop could decode the following frame before
the handshake thread stored the negotiated protocol version and peer
domain ID. This race could cause the next frame to be handled without
the required connection state.

The decoder now stores the protocol version and domain ID while decoding
the domain-connect reply, before it publishes the reply downstream.
Because Netty processes frames in order for each channel, every
subsequent frame observes the initialized connection state.

This change applies to both standard and reverse outbound connections.
It also simplifies the shared outbound connection setup and makes the
domain ID holder atomically enforce its write-once contract.

---------


## [3.7.3] - 2026-10-28

### feat: fix padding bug backwards compatibility  ([#227](https://github.com/casualcore/casual-java/issues/227))
*  configurable strict network validation for decoded messages.

Strict validation is enabled by default. 

When interacting with casual-java 3.4.4 or earlier, set
`strictNetworkValidation` to `false` because those
versions add eight trailing bytes to service call requests.

The setting is available through `casual-config.json` and the
`CASUAL_NETWORK_PROTOCOL_STRICT_VALIDATION` environment variable.

## [3.7.2] - 2026-10-23

### feat: produce less artifacts when publishing to maven central ([#226](https://github.com/casualcore/casual-java/issues/226))
This is done by bumping gradle to the latest version: 9.8.2


## [3.7.1] - 2026-10-13

### feat: expose domain disconnect to connection listeners ([#222](https://github.com/casualcore/casual-java/issues/222))
Notify connection observers when a domain disconnects

Connection observers previously received topology updates but were not
notified when a remote domain started disconnecting. Callers therefore
continued using the connection until a later validation cycle or service
call detected the disconnect.

This change adds a domain-disconnect callback to `ConnectionObserver`.
When a `DOMAIN_DISCONNECT_REQUEST` arrives, the network connection
records the disconnect before notifying observers with the remote domain
ID. An observer failure is logged and does not prevent other observers
from receiving the event.

Observer registration follows the negotiated protocol capabilities:

- Protocol 1.0 does not register observers because it supports neither
event.
- Protocol 1.1 supports domain-disconnect notifications.
- Protocol 1.2 and later also support topology-update notifications.

## [3.7.0] - 2026-10-06

### feat: reverse outbound ([#216](https://github.com/casualcore/casual-java/issues/216))
Adding reverse outbound support in symmetry with reverse inbound that is
already implemented.

Reverse outbound pools integrate with the standard JCA outbound
connection pool model. Each connected EIS acts as a virtual subpool, so
Casual Caller can select and use the EIS through the standard outbound
connection API.

To use this feature, configure one or more reverse outbound pools. You
do not need to change your application code.

- Add named reverse outbound configuration and resource adapter
lifecycle management.
- Route accepted connections through domain-pinned managed connections
and reverse network pools.
- Support multiple physical connections from the same remote domain.
- Reuse the outbound handshake for accepted channels and close channels
when the handshake fails.
- Expose pending inbound and outbound transaction counts - useful for
debugging
- Fix handling of SERVICE_CALL_REQUEST_V_1_5 messages on reverse inbound
connections.
- Fix CasualServer to use boss group for accept and worker group for
client work instead of a single worker group

---------


## [3.5.1] - 2026-10-06

### fix: Correct zero padding of XID
Improved hex-byte parsing by swapping to new java.util.HexFormat
introduced in Java 17

Previously leading zeroes in gtrid/bqual were lost, now they are
included

For example, with XID gtrid=0x0001, bqual=0x0002, format=42
previously this formatted as "1:2:42", now should yield
"0001:0002:42" which also is the same behavior as the main casual
product

Refs: [#215](https://github.com/casualcore/casual-java/issues/215)

## [3.5.0] - 2026-09-17

### fix: prepare rb and race condition fix plus ensure pool usage only ([#214](https://github.com/casualcore/casual-java/issues/214))
Fix transaction cleanup and pooled connection lifecycle

  - Remove inbound transaction entries when prepare returns XA_RB*.
- Prevent reacquiring connections after their final reference is
released.
- Reject connection allocation when the remote domain is disconnecting.
  - Move domain-disconnect queries from connection handles to factories.
  - Require a nonblank network pool name and positive pool size.
  - Remove the unpooled connection path.
  - Correct network listener null validation.
  - Add regression tests and update pooling documentation.

## [3.4.8] - 2026-06-22

### feat: add static code analysis with spot bugs ([#212](https://github.com/casualcore/casual-java/issues/212))
Add static code analysis with spot bugs tooling.
Integrated spot bugs output with sonar reporting.
Resolved all resulting reported issues.

## [3.4.7] - 2026-06-16

### feat: changes for quarkus ([#211](https://github.com/casualcore/casual-java/issues/211))
Added an API to add handlers found via SPI - this is needed for the
quarkus extension.

The quarkus extension still uses SPI to find any handlers but in dev
mode it also needs to register them.
It is only used by the quarkus extension, in a Java application server -
everything works as before.

Expose the inbound transaction registry via CasualResourceAdapter - used
by the quarkus extension.

Changes to robustness found during soak testing:
* expose an API to know if the connection is currently disconnecting -
used by casual caller to not issue any service/queue calls
* use the pool address instead of domain id in XAResource start/end -
there is no need for any network call here and it serves the same
purpose
* in the NettyNetworkConnection - when the domain is disconnecting, only
messages allowed are XA messages.

## [3.4.6] - 2026-05-21

### build: allow local publish without signing ([#208](https://github.com/casualcore/casual-java/issues/208))
Fixes https://github.com/casualcore/casual-java/issues/207

Fix to allow `publishToMavenLocal` gradle task to run if you do not have
casual gpg key setting configured.

Additional `types` for conventional commits.

## [3.4.5] - 2026-05-20

### feat: gateway protocol version 1.5 ([#206](https://github.com/casualcore/casual-java/issues/206))
Implementation of gateway protocol version 1.5.

Added new messages for:
* service call request
* service call reply

New `headers` in request and reply messages are available in
`CasualHeaders` as part of `CasualBuffer` objects.

## [3.4.4] - 2026-04-22

### chore: networking cleanup ([#204](https://github.com/casualcore/casual-java/issues/204))
Cleanup the networking code to remove unused code and reuse common
elements.
Bump sonar to latest version and resolve outstanding issues.

## [3.4.3] - 2026-04-20

### fix: Error handling for inbound ([#203](https://github.com/casualcore/casual-java/issues/203))
Fixes several possible inbound-issues where exceptions are thrown:
- Service handler throws, make sure a correct error code is set ensuring
that some error response is sent to casual.
- CasualServiceCallWork::issueCall throws outside of try, now JCA work
listener handles thrown exception.

Both fixes add better error handling and ensure the callee casual domain
does not hang waiting for a reply (at least until a timeout is reached).

Refs: [#96](https://github.com/casualcore/casual-java/issues/96) [#101](https://github.com/casualcore/casual-java/issues/101)

## [3.4.2] - 2026-04-08

### feat: user defined code ([#202](https://github.com/casualcore/casual-java/issues/202))
Service call events should include user defined code when using gateway
protocol version `>=` 1.3

## [3.4.1] - 2026-04-02

### feat: changes for quarkus ([#200](https://github.com/casualcore/casual-java/issues/200))
Changes needed when running outside of a JEE application server:
* no ManagedExecutorService used by interface type
* for conversation, fallback to non managed executor service

We also make sure that we do not try to start any new reverse inbound
connections
if the domain is going down.

## [3.4.0] - 2026-04-01

### feat: Add support for casual gateway protocol versions 1.3 and 1.4 ([#197](https://github.com/casualcore/casual-java/issues/197))
Adds full support for casual 1.7 and gateway protocol versions 1.3 and
1.4, introducing distributed tracing via span IDs, structured queue
error codes and extended queue discovery metadata.

Compatibility tested with casual versions:
* 1.6.18
* 1.7.10
* `>=` 1.8.13 (earlier issues fixed in this release)

Protocol 1.3
- Distributed tracing: Service call requests and conversation connect
messages now carry a parentSpan (8-byte span ID), enabling end-to-end
tracing across services. Tracing context
propagates across thread boundaries via InboundThreadLocal and the
Concurrent utility.
- Queue error codes: Enqueue and dequeue replies carry a structured
QueueErrorCode (OK, NO_MESSAGE, NO_QUEUE, ARGUMENT, SYSTEM, SIGNALED),
surfaced via EnqueueReturn and DequeueReturn.
- Service call reply: XID removed from wire format for >= 1.3.
  - Dequeue reply: Limited to at most one message.
  
  Protocol 1.4

- Extended queue discovery metadata: Discovery reply Queue objects gain
retryDelay, enqueueEnabled, and dequeueEnabled fields, exposed via
QueueDetails.
  
For testing, we have changed the binary test files to base64 encoded
files. This data can then be retrieved via the protocol description from
casual. Since that data is only the actual payload without the header -
a tool that creates complete base 64 encoded messages has been added.

---------


## [3.3.9] - 2026-01-28

### feat: updates to follow JCA version 2.1.0 ([#195](https://github.com/casualcore/casual-java/issues/195))
Fixes [#190](https://github.com/casualcore/casual-java/issues/190)

Updated XML deployment descriptors from Java EE to Jakarta EE namespaces
for compatibility with Jakarta EE 9+ application servers (e.g., JBoss
EAP 8.x, WildFly 27+).

---------


## [3.3.8] - 2025-11-06

### docs: wildfly deployment ([#192](https://github.com/casualcore/casual-java/issues/192))
Updated wildfly deployment description with regards to gson no longer
being wanted in the casual-jca global module as well that you need to
enable wildfly graceful tx shutdown for graceful shutdown being able to
function as wanted.

## [3.3.7] - 2025-06-04

### chore: update maven central publishing ([#187](https://github.com/casualcore/casual-java/issues/187))
Changes required for publishing to maven central after the sunsetting of
OSSRH.
https://central.sonatype.org/news/20250326_ossrh_sunset/

## [3.3.6] - 2025-05-12

### chore: bumping netty to latest version ([#186](https://github.com/casualcore/casual-java/issues/186))
netty bumped to version 4.1.121.Final

## [3.3.5] - 2025-05-07

### feat: handle graceful shutdown ([#185](https://github.com/casualcore/casual-java/issues/185))
When there is a graceful shutdown we:
* drain the current in flight transactions
* return TPENOENT for new outbound requests

## [3.3.4] - 2025-04-16

### feat: inbound gw protocol bumps casual 1.6 ([#183](https://github.com/casualcore/casual-java/issues/183))
casual-jca now supports protocol version 1.0, 1.1, 1.2 on both outbound,
inbound and reverse inbound connections.

Previously inbound and reverse inbound were locked to 1.0.

## [3.3.3] - 2025-03-31

### chore: missing changelog entry ([#182](https://github.com/casualcore/casual-java/issues/182))
Missing changelog entry added.

## [3.3.2] - 2025-01-13
### chore(changelog): initial auto tagging and changelog updating ([#157](https://github.com/casualcore/casual-java/issues/157))

After this, all commits are required to follow:
https://www.conventionalcommits.org/en/v1.0.0/

The squash message that is created is the same as for the PR, you are
*NOT* allowed to change this.
Thus create a very good conventional commit message for the PR.
If you change it before squash merging, it will merge it but there is an
extra check that will fail and email that it failed - thus it would then
have to be reverted.

## [3.3.1] - 2025-01-13
### Feature/3.2/unmarshall all null values ([#143](https://github.com/casualcore/casual-java/issues/143))

* handle null values correctly
* This fixes [#131](https://github.com/casualcore/casual-java/issues/131)

## [3.3.0] - 2024-12-10
### Feature/3.2/code needed for conversation support in casual caller ([#141](https://github.com/casualcore/casual-java/issues/141))

Instead of returning a Conversation we now return a TpConnectReturn which potentially wraps a ErrorState and a potential Conversation if ErrorState == ErrorState.OK.
It is auto closable and should be used in a try with resources context.

The user should check the ErrorState before using the Conversation, this is in the same way as tp(a)call and ServiceReturn.

This code will be used in casual caller to support conversation as well.

## [3.2.50] - 2024-12-10
### Feature/3.2/initialise fielded on startup ([#140](https://github.com/casualcore/casual-java/issues/140))

* Try to initialise fielded on startup if the user has provided a configuration for the file.

## [3.2.49] - 2024-12-09
### Feature/3.2/bundle gson ([#138](https://github.com/casualcore/casual-java/issues/138))

Make sure that gson is not needed in the global module since this polluted all deployed applications with that specific gson implementation.

Two new modules:

casual-json-provider - provides our JsonProvider implementation as well as the dependency on our gson version
casual-api-spi-impl - Module that wraps all our spi modules, currently only casual-json-provider. This is the module that other applications should depend on.

## [3.2.48] - 2024-11-28
### Bugfix/3.2/inbound discovery with custom service handlers ([#130](https://github.com/casualcore/casual-java/issues/130))

* Utilise all available ServiceHandlers to check if services are available during startup of inbound in Discover mode.

## [3.2.47] - 2024-11-21
### Bugfix/3.2/configuration mode not honoured ([#126](https://github.com/casualcore/casual-java/issues/126))

* Refactoring configuration functionality to ensure correctness of resulting configuration values.
* Simplifying configuration to flatter property based structure for ease of retrieval.
* Consolidating location for definition of defaults and reading of environment variables for all configuration options.

## [3.2.46] - 2024-11-01
### trid unique per resource, not global ([#127](https://github.com/casualcore/casual-java/issues/127))

For wildfly, the trid should be unique per resource - not global as it is for wls as wls handles it differently.

## [3.2.45] - 2024-10-07
### Feature/3.2/java 17 sonar fixes ([#123](https://github.com/casualcore/casual-java/issues/123))

Java 17 sonar fixes.
There are still 2 issues found, that ServiceReturn and CasualFielded should be made into records.
That is correct, however they live in the API and we would need to do a major release to fix that.

Thus they should remain as issues, no suppression, until we make a major release can convert them into records.

## [3.2.44] - 2024-09-27
### Feature/3.2/execution sticky ([#122](https://github.com/casualcore/casual-java/issues/122))

In the service call API, expose methods, tp(a)call, that additionally accepts a execution id.

casual-caller will make use of this new API when n number of service calls are made in the same transaction and sticky is enabled.
The same execution will then be used for all service calls in the same transaction and it will help with traceability.

## [3.2.43] - 2024-09-09
### bugfix/3.2/reverse inbound make sure inet address is not resolved and cached

Let netty handle DNS-resolution

This fixes a bug where we would cache a resolved InetSocketAddress.

The intention is now clear, we never hand over a resolved InetSocketAddress to netty.

## [3.2.42] - 2024-06-12
### Feature/3.2/reverse inbound share event loop group ([#118](https://github.com/casualcore/casual-java/issues/118)) ([#119](https://github.com/casualcore/casual-java/issues/119))

* All reverse inbound clients now shares the same event loop group instead of creating a new per connection
   This works the same way as it currently does for outbound connections.
* New root property useEpoll - can also be set via env var CASUAL_USE_EPOLL
* If set to true, epoll is used for outbound, inbound and reverse inbound
* New root property unmanaged - can also be configured via env var CASUAL_UNMANAGED
   If set to true, outbound and reverse inbound runs using a managed executor ( only supported on jboss/wildfly currently)
* Netty version bump to 4.1.110.Final

The deprecated configuration options re epoll and unmanaged will be removed in a future version.

## [3.2.41] - 2024-05-15
### feature/3.2/event client do not set json object limit ([#116](https://github.com/casualcore/casual-java/issues/116))

* no user limit
* it is actually max buffer length, default is fine

## [3.2.40] - 2024-05-15
### bugfix/event client receives close in shutdown inside jvm ([#115](https://github.com/casualcore/casual-java/issues/115))

* EventClient passes along itself in the disconnected callback
* EventClient guard so that it does notify observer if the user called close
* EventServer close - changes so that it works in test as well


## [3.2.39] - 2024-05-08
### Feature/3.2/casual test ([#114](https://github.com/casualcore/casual-java/issues/114))

* Initial embedded server structure.

* Added event client tests connect and receiving messages. Random port allocation for event server. Enable concurrent instances using domainId. Fix issue with event client using linux specific netty channel and group.

* Add multi client test. Bump version.

* PR comment fixes. Fix newBuilder. Revert * imports. Code formatting. Explicit null check on publishEvent.

## [3.2.38] - 2024-05-02
### allow real, optional, method as well ([#112](https://github.com/casualcore/casual-java/issues/112))

* allow real, optional, method as well

## [3.2.37] - 2024-05-02
### Bugfix/3.2/log tool handle all messages ([#111](https://github.com/casualcore/casual-java/issues/111))

* handle all message types and test that we do

## [3.2.36] - 2024-04-23
### Feature/3.2/event client ([#108](https://github.com/casualcore/casual-java/issues/108))

* Event client, simple and efficient client to handle service call events.
* Now also with a connect future for usage in test clients.

## [3.2.35] - 2024-04-16
### reverse-inbound: connection backoff

Added a backoff delay before retrying connections when reverse-inbound can't connect.

This fixes an issue where connection retries were performed rapidly which could cause excessive logging and even cause out-of-memory errors on servers with small heap.

The backoff will increment the delay time for each failure for a specific connection, up to some configurable max connection backoff for reverse-inbound (30 seconds).

## [3.2.34] - 2024-04-15
### Feature/3.2/event service testability ([#105](https://github.com/casualcore/casual-java/issues/105))

* Update to allow withStart and withEnd on event. Refactor time functions into InstantUtil.

* Enable configuration for event server shutdown duration.

* Make EventServer constructor private.

## [3.2.33] - 2024-03-28
### Feature/3.2/sphinx docs ([#103](https://github.com/casualcore/casual-java/issues/103))

* sphinx documentation

## [3.2.32] - 2024-03-19
### feature/3.2/metric events ([#99](https://github.com/casualcore/casual-java/issues/99))

Event Server - will only ever be available on 3.2
Sonar version bump
Gradle version bump
System lambda version bump


## [3.2.31] - 2024-03-01
### do not run prepare, commit, rollback on netty threads ([#97](https://github.com/casualcore/casual-java/issues/97))

Reverse inbound is in fact a client and as such we do not want prepare/commit/rollback to run on any of nettys networking threads.
This is especially true since in fact an inbound prepare can result in an oubound prepare call via CasualXAResource, that then blocks that thread until an answer is received.

All of the operations are expected to be short running as they are not service calls, service calls stil run on the supplied work manager.

## [3.2.30] - 2024-02-06
### bugfix/3.2/reverse-inbound-use-own-worker-group



## [3.2.29] - 2024-01-30
### feature/3.2/logging

* Log all available information in inbound message listener
* Enable setting the netty log handler level for outbound/inbound and reverse inbound

## [3.2.27] - 2023-11-16
### Buggfix/3.2/honour tpnoreply

A non transactional tpacall with flags TPNOREPLY should never return nor expect an answer

## [3.2.26] - 2023-10-19
### buggfix/3.2/pass real method to buffer handlers ([#81](https://github.com/casualcore/casual-java/issues/81))

The real method needs to be available for buffer handlers since annotations may only exist there and not on the proxy method.
We also future proof the API by using a wrapper class for the inbound request info that can be further expanded upon when need be.

Other changes:
  * for spock using Java 17
   * using bytebuddy instead of cglib since it gives better error messages when things go wrong
   * up version of netty to 4.1.100

## [3.2.25] - 2023-08-31
### Feature/3.2/topology update

Bump and support protocol version 1.2
It adds a topology updated event that we expose via CasualConnection.

It means that the services known for that connection has changed in some way.
This is useful information for any application that caches such data.

## [3.2.24] - 2023-06-12
### feature/3.2/casual protocol 1.1 outbound ([#76](https://github.com/casualcore/casual-java/issues/76)) ([#77](https://github.com/casualcore/casual-java/issues/77))

Handle domain disconnect request by casual.
Note, this is for outbound connections only.

## [3.2.23] - 2023-05-17
### Feature/3.2/inbound log waiting for service registration

If the inbound startup mode is discovery, log the initial set of services and keep logging which service registrations that inbound is still waiting for.
This is due to a demand from a customer and it is not an unreasonable request.

## [3.2.22] - 2023-04-06
### name change of SPI Extension file ([#67](https://github.com/casualcore/casual-java/issues/67))



## [3.2.21] - 2023-04-05
### netty bump to 4.1.91.Final



## [3.2.20] - 2023-04-05
### missed comments



## [3.2.19] - 2023-04-05
### Jakarta EE note



## [2.2.34] - 2024-10-09
### Feature/2.2/execution sticky ([#124](https://github.com/casualcore/casual-java/issues/124))

In the service call API, expose methods, tp(a)call, that additionally accepts a execution id.

casual-caller will make use of this new API when n number of service calls are made in the same transaction and sticky is enabled.
The same execution will then be used for all service calls in the same transaction and it will help with traceability.

## [2.2.33] - 2024-09-10
### Let netty handle DNS-resolution ([#121](https://github.com/casualcore/casual-java/issues/121))

This fixes a bug where we would cache a resolved InetSocketAddress.

The intention is now clear, we never hand over a resolved InetSocketAddress to netty.

## [2.2.32] - 2024-06-12
### Feature/2.2/reverse inbound share event loop group ([#118](https://github.com/casualcore/casual-java/issues/118))

* All reverse inbound clients now shares the same event loop group instead of creating a new per connection
   This works the same way as it currently does for outbound connections.
* New root property useEpoll - can also be set via env var CASUAL_USE_EPOLL
* If set to true, epoll is used for outbound, inbound and reverse inbound
* New root property unmanaged - can also be configured via env var CASUAL_UNMANAGED
   If set to true, outbound and reverse inbound runs using a managed executor ( only supported on jboss/wildfly currently)
* Netty version bump to 4.1.110.Final

The deprecated configuration options re epoll and unmanaged will be removed in a future version.

## [2.2.31] - 2024-05-06
### allow real optional method as well ([#113](https://github.com/casualcore/casual-java/issues/113))

allow real optional method as well

## [2.2.30] - 2024-04-19
### Bugfix/2.2/log tool handle all messages ([#109](https://github.com/casualcore/casual-java/issues/109))

* handle all message types and test that we do

## [2.2.29] - 2024-04-16
### reverse-inbound: connection backoff

Added a backoff delay before retrying connections when reverse-inbound can't connect.

This fixes an issue where connection retries were performed rapidly which could cause excessive logging and even cause out-of-memory errors on servers with small heap.

The backoff will increment the delay time for each failure for a specific connection, up to some configurable max connection backoff for reverse-inbound (30 seconds).

## [2.2.28] - 2024-03-04
### do not run prepare, commit, rollback on netty threads ([#97](https://github.com/casualcore/casual-java/issues/97)) ([#98](https://github.com/casualcore/casual-java/issues/98))

Reverse inbound is in fact a client and as such we do not want prepare/commit/rollback to run on any of nettys networking threads.
This is especially true since in fact an inbound prepare can result in an oubound prepare call via CasualXAResource, that then blocks that thread until an answer is received.

All of the operations are expected to be short running as they are not service calls, service calls still run on the supplied work manager.

## [2.2.27] - 2024-02-06
### bugfix/2.2/reverse-inbound-use-own-worker-group



## [2.2.26] - 2024-02-06
### feature/3.2/logging ([#90](https://github.com/casualcore/casual-java/issues/90))

* Log all available information in inbound message listener
* Enable setting the netty log handler level for outbound/inbound and reverse inbound

## [2.2.25] - 2023-11-16
### Buggfix/2.2/honour tpnoreply ([#83](https://github.com/casualcore/casual-java/issues/83))

A non transactional tpacall with flags TPNOREPLY should never return nor expect an answer

## [2.2.24] - 2023-10-19
### buggfix/2.2/pass real method to buffer handlers ([#82](https://github.com/casualcore/casual-java/issues/82))

* The real method needs to be available for buffer handlers since annotations may only exist there and not on the proxy method.
We also future proof the API by using a wrapper class for the inbound request info that can be further expanded upon when need be.

Other changes:
  * spock, same changes as for 3.2
  * using bytebuddy instead of cglib since it gives better error messages when things go wrong
  * up version of netty to 4.1.100

* version bump

## [2.2.23] - 2023-08-31
### Feature/2.2/topology update

Bump and support protocol version 1.2
It adds a topology updated event that we expose via CasualConnection.

It means that the services known for that connection has changed in some way.
This is useful information for any application that caches such data.

## [2.2.22] - 2023-06-12
### Feature/2.2/casual protocol 1.1 outbound ([#76](https://github.com/casualcore/casual-java/issues/76))

Handle domain disconnect request by casual.
Note, this is for outbound connections only.

## [2.2.21] - 2023-05-17
### Feature/2.2/inbound log waiting for service registration

If the inbound startup mode is discovery, log the initial set of services and keep logging which service registrations that inbound is still waiting for.
This is due to a demand from a customer and it is not an unreasonable request.

## [2.2.20] - 2023-04-05
### netty bump to 4.1.91.Final



## [2.2.19] - 2023-04-04
### casual caller external ([#66](https://github.com/casualcore/casual-java/issues/66))

casual caller is now external and lives here:
https://github.com/casualcore/casual-caller
test code moved here:
https://github.com/casualcore/casual-java-test-apps

## [2.2.18] - 2023-03-28
### wls needs Stateless annotation ([#65](https://github.com/casualcore/casual-java/issues/65))

It works fine on wildfly without the Stateless annotations but for wls that is not so.

## [2.2.17] - 2023-03-24
### Feature/make casual service handler extensible ([#63](https://github.com/casualcore/casual-java/issues/63))

A 3rd party user may want to extend the functionality of CasualServiceHandler.
This is accomplished by implementing ServiceHandlerExtension which is loaded via SPI.

This feature has been verified by a 3rd party that it fulfills their needs and we think it will most likely fulfill other 3rd parties needs as well.

Stateless is removed from any SPI classes as that was something that accidently was not removed once we moved to using SPI.


## [2.2.16] - 2023-03-08
### Feature/maven central publishing[#17](https://github.com/casualcore/casual-java/issues/17) ([#62](https://github.com/casualcore/casual-java/issues/62))

Enable publishing to maven central, requires gpg signing key and uses manual staging release through sonar type ui.

## [2.2.15] - 2023-02-07
### Feature/stop jndi search timer if trigger mode and inbound started ([#61](https://github.com/casualcore/casual-java/issues/61))

If inbound mode is trigger and inbound has started, there is no need for the JNDI search timer to continue running.
This since when running in trigger mode, no dynamic deployments are expected.

## [2.2.14] - 2023-02-01
### Feature/casual xa is same rm ([#60](https://github.com/casualcore/casual-java/issues/60))

This feature solves issue [#59](https://github.com/casualcore/casual-java/issues/59) 
From the JTA spec:
"If the target transaction already has another XAResource object participating
in the transaction, the transaction manager invokes the XAResource.isSameRM
method to determine if the specified XAResource represents the same resource
manager instance. This information allows the transaction manager to group the
resource managers that are performing work on behalf of the transaction.
If the XAResource object represents a resource manager instance that has
seen the global transaction before, the transaction manager groups the newly
registered resource together with the previous XAResource object and ensures
that the same resource manager only receives one set of prepare-commit calls for
completing the target global transaction."

We store the domain id of the resource manager we are connected to during the initial handshake.
We match on the domain id, if it is the same domain id then it is the same resource manager.

## [2.2.13] - 2023-01-18
### Feature/discovery request names sorted and unique ([#56](https://github.com/casualcore/casual-java/issues/56))

Domain discovery request messages should always have the service/queue names unique and sorted.
This is due to a gateway protocol change.

## [2.2.12] - 2023-01-13
### Reduce logging from WARN to FINEST when jndi lookup fails - add exception stack. ([#55](https://github.com/casualcore/casual-java/issues/55))



## [2.2.11] - 2023-01-11
### Feature/optional inbound delay start of server ([#53](https://github.com/casualcore/casual-java/issues/53))

This is an optional setting to help with a problem that we've only seen on wls.
When starting the appserver, during the call to endPointActivation on the resource adapter, if there are incoming domain discoveries it may happen that we do not get a handle via the MessageEndpointFactory.
This then throws, which is according to the specification.
However, it never self heals - that is, the activation never completes.

With this optional setting a user can set an initial so that we delay the start of the inbound server.
The endpointActivation call from the appserver runs in another thread and should thus always be able to become activated and not trip over itself.

## [2.2.10] - 2022-12-16
### log start inbound exception as SEVERE ([#52](https://github.com/casualcore/casual-java/issues/52))

exceptions when starting inbound should be logged as SEVERE not WARNING

## [2.2.9] - 2022-11-28
### Feature/more logging ([#50](https://github.com/casualcore/casual-java/issues/50))

* prepared, log if XA_RDONLY
* start/end log flag also by name
* inbound start work, better logging overall


## [2.2.8] - 2022-11-16
### finest instead of info logging ([#47](https://github.com/casualcore/casual-java/issues/47))

Use finest instead of info, we need to be careful not to accidentally spam logs

## [2.2.7] - 2022-10-26
### Feature/inbound epoll ([#43](https://github.com/casualcore/casual-java/issues/43))

Inbound with epoll option.

## [2.2.6] - 2022-10-25
### Feature/reverse inbound ([#42](https://github.com/casualcore/casual-java/issues/42))

Reverse inbound, it is not a part of the JCA specification - however the opposite is available in casual, reverse outbound, so for symmetry reasons this feature is implemented.

## [2.2.5] - 2022-10-19
### Feature/jdk 8 11 17 ([#39](https://github.com/casualcore/casual-java/issues/39))

Can use jdk 8, 11 or 17 to compile.
Still going with java 8 byte code generation.

## [2.2.4] - 2022-10-14
### Feature/netty epoll ([#38](https://github.com/casualcore/casual-java/issues/38))

This enables us to choose if Netty should use NIO ( default) or epoll.

According to Netty's [documentation](https://netty.io/wiki/native-transports.html) it may give us less garbage and better throughput so it makes sense to provide the option to use it.

To enable epoll, you either set CASUAL_OUTBOUND_USE_EPOLL to true or in the outbound section of your configuration file you add - "useEpoll": true.

Note, this does affect our packaging since now netty-transport-native-epoll will always be available, even when using NIO.
That in itself is not a problem.

## [2.2.3] - 2022-10-12
### Feature/revert domain id ([#37](https://github.com/casualcore/casual-java/issues/37))

Revert domain id changes.
One pool is supposed to go towards one EIS only, if need be - by configuring only one physical connection.

casual-caller reverted to implementation from tag: 2.0.2 + using the current QueueInfo API.

## [2.2.2] - 2022-10-10
### Feature/network pooling ([#36](https://github.com/casualcore/casual-java/issues/36))

We provide the ability to configure the number of physical network connections per pool.
This is done by setting 2 additional attributes on the pool - NetworkConnectionPoolName and NetworkConnectionPoolSize.
This in addition to the old pool attributes, HostName and PortNumber.

If they are not configured then we still go with the 1-1 Managed Connection, physical network connection ratio.

## [2.1.3] - 2022-09-20
### Feature/pooling backed by randomness ([#34](https://github.com/casualcore/casual-java/issues/34))

When connecting via a load balancer, each physical connection in a pool may be connected to different casual domains.
Thus they can each have their own set of queues and services and we need to take that into account.
We make it so that for each call we can provide the domain id so that the appserver can match on that and return a handle for which the physical connection has that exact domain id.

We record each domain id per host:port ( address) combination for all new ManagedConnections that the appserver creates.
This data can then be queried by casual-caller.
Casual-caller does this by polling, by default each 10s, and then updating the state of the world.

## [2.0.2] - 2022-07-29
### expose casual domain id and connection gone

See https://github.com/casualcore/casual-java/issues/31

This is the first part to solve that issue.
The second part is to change casual-caller to make use of this.

## [2.0.1] - 2022-06-16
### Reduce log level from WARNING to FINEST ([#30](https://github.com/casualcore/casual-java/issues/30))



## [2.0.0] - 2022-06-08
### no optional parameter ([#27](https://github.com/casualcore/casual-java/issues/27))

Remove any Optional parameters since we do not know if they have been consumed before being passed on.

## [1.2.1] - 2022-06-02
### Feature/gradle upgrade ([#26](https://github.com/casualcore/casual-java/issues/26))

* Update gradle to 7.4.2, remove propdeps plugin, fix configurations, remove warnings.

## [1.2.0] - 2022-05-09
### Feature/test app ([#23](https://github.com/casualcore/casual-java/issues/23))

* Start of test application with 2 exposed java services, javaEcho/javaForward. To be expanded upon.
* Make Flag serializable in case it is used by value rather than by reference

## [1.1.0] - 2022-05-08
### Feature/casual caller needs to handle connection reestablished better ([#21](https://github.com/casualcore/casual-java/issues/21))

* When a previously known connection goes away and comes back again, rediscovery of all known services/queues ( for all connections) needs to be issued and the caches repopulated with the result of that discovery.
