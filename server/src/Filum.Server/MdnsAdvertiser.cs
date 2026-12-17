using System.Net;
using Filum.Core;
using Makaretu.Dns;

namespace Filum.Server;

/// <summary>
/// Advertising the service on the local network over mDNS (protocol §4.1).
///
/// Why bother, when the client keeps a route set and refreshes it itself (§4.4)? Because
/// that mechanism has one gap: it updates only when **at least one** stored route works.
/// A phone that was away from home during the week the router changed, and has no overlay
/// network, has nothing to bootstrap from.
///
/// mDNS closes that gap: on the same network the server can be found without knowing its
/// address, and the key fingerprint in the TXT record rejects other people's instances
/// before a connection is even attempted.
/// </summary>
public sealed class MdnsAdvertiser(
    FilumOptions options,
    CertificateStore certificates,
    MdnsNetwork network,
    TimeProvider time,
    ILogger<MdnsAdvertiser> logger) : IHostedService, IDisposable
{
    /// <summary>The service type from §4.1. The name is part of the protocol and cannot change.</summary>
    public const string ServiceType = "_filum._tcp";

    /// <summary>
    /// How often the computer's addresses are compared with the advertised ones. A new
    /// address is advertised 10-20 s after it appears, and a check is one look at the
    /// interface table.
    /// </summary>
    internal static readonly TimeSpan AddressCheckInterval = TimeSpan.FromSeconds(10);

    private readonly Lock _gate = new();
    private MulticastService? _multicast;
    private ServiceDiscovery? _discovery;
    private ITimer? _addressCheck;
    private HashSet<IPAddress> _advertised = [];
    private HashSet<IPAddress> _lastSeen = [];

    public string InstanceName => BuildInstanceName(certificates.Pin);

    /// <summary>The records the responder answers from; null while nothing is advertised.</summary>
    internal ServiceDiscovery? Discovery => _discovery;

    /// <summary>
    /// The instance name: <c>filum-</c> plus the first eight characters of the key fingerprint.
    ///
    /// The same string goes into the pairing code's <c>s</c> field, so the phone can match
    /// an advertisement to the server it paired with even before
    /// it reads the TXT record.
    /// </summary>
    public static string BuildInstanceName(string pin) => $"filum-{pin[..8]}";

    public Task StartAsync(CancellationToken cancellationToken)
    {
        if (!options.EnableMdns)
        {
            logger.LogInformation("Filum: mDNS advertising disabled in configuration");
            return Task.CompletedTask;
        }

        try
        {
            _multicast = network.CreateService();
            Advertise(network.Addresses());
            _multicast.Start();
            _addressCheck = time.CreateTimer(_ => FollowAddresses(), null,
                                             AddressCheckInterval, AddressCheckInterval);

            logger.LogInformation("Filum: advertising {Instance}.{Type} on port {Port}",
                                  InstanceName, ServiceType, options.Port);
        }
        catch (Exception ex)
        {
            // Advertising is a convenience, not a precondition. A firewall, missing
            // multicast permissions or a network without multicast support must not
            // stop the server from accepting a backup.
            logger.LogWarning(ex, "Filum: could not start mDNS advertising; " +
                                  "the phone will still find the server by its stored addresses");
            Dispose();
        }

        return Task.CompletedTask;
    }

    public Task StopAsync(CancellationToken cancellationToken)
    {
        Dispose();
        return Task.CompletedTask;
    }

    public void Dispose()
    {
        lock (_gate)
        {
            _addressCheck?.Dispose();
            _addressCheck = null;

            _discovery?.Dispose();
            _discovery = null;

            _multicast?.Stop();
            _multicast?.Dispose();
            _multicast = null;
        }
    }

    /// <summary>
    /// Advertises the service with A and AAAA records for the given addresses, in place of
    /// whatever was advertised before.
    /// </summary>
    private void Advertise(IReadOnlyCollection<IPAddress> addresses)
    {
        var profile = new ServiceProfile(InstanceName, ServiceType, (ushort)options.Port, addresses);

        profile.AddProperty("v", "1");
        profile.AddProperty("k", certificates.Pin);
        profile.AddProperty("n", Environment.MachineName);

        // A new catalog rather than the new profile added to the old one: the catalog only
        // ever adds records under a name, so the old address would still be answered.
        _discovery?.Dispose();
        _discovery = new ServiceDiscovery(_multicast);
        _discovery.Advertise(profile);

        _advertised = [.. addresses];
        _lastSeen = _advertised;
    }

    /// <summary>
    /// Moves the advertisement to the computer's addresses once they have changed and been
    /// the same at two checks in a row.
    ///
    /// The library reopens its sockets only when a network interface appears or disappears,
    /// and a service profile takes its A records once, when it is built. Without this check a
    /// new address on the same interface - a DHCP lease on another network, say - would leave
    /// the server answering on the old address with the old records until a restart.
    ///
    /// Addresses change in bursts (an interface goes down, comes back, gets a lease), so the
    /// advertisement follows the state they settle in rather than every step.
    /// </summary>
    private void FollowAddresses()
    {
        try
        {
            lock (_gate)
            {
                if (_multicast is null)
                    return;

                HashSet<IPAddress> current = [.. network.Addresses()];
                var settled = current.SetEquals(_lastSeen);
                _lastSeen = current;
                if (!settled || current.SetEquals(_advertised))
                    return;

                Advertise(current);
                // Start() on a running service is the library's way to rebind: it forgets the
                // interfaces it knew and opens sockets on the current addresses.
                _multicast.Start();

                logger.LogInformation("Filum: the computer's addresses changed; mDNS now advertises {Addresses}",
                                      string.Join(", ", current));
            }
        }
        catch (Exception ex)
        {
            // An exception escaping a timer callback would end the whole server, and
            // advertising is not worth that (see StartAsync).
            logger.LogWarning(ex, "Filum: could not move mDNS advertising to the new addresses; " +
                                  "the phone will still find the server by its stored addresses");
        }
    }
}

/// <summary>
/// What mDNS advertising takes from the computer: its addresses and a multicast service to
/// answer on them. Tests pass their own, to change the addresses without a network.
/// </summary>
public sealed record MdnsNetwork(
    Func<IReadOnlyCollection<IPAddress>> Addresses,
    Func<MulticastService> CreateService)
{
    /// <summary>
    /// The computer's own: the addresses a service profile takes by default and a multicast
    /// service on every interface.
    /// </summary>
    public static MdnsNetwork System { get; } = new(
        () => [.. MulticastService.GetLinkLocalAddresses()],
        () => new MulticastService());
}
