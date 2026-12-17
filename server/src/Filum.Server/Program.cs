using System.Net;
using Filum.Core;
using Filum.Server;
using Filum.Server.Components;
using Microsoft.Extensions.Hosting.WindowsServices;
using Microsoft.Extensions.Options;

var builder = WebApplication.CreateBuilder(args);

// The same executable runs as an ordinary program and as a Windows service.
// The call detects which mode it started in, so launching from a command line
// behaves no differently.
//
// The service is what lets the backup keep working with no user logged in. What it
// cannot do is display an interface - session 0 forbids it - which is why
// the tray icon is a separate process (ADR-010).
builder.Host.UseWindowsService(options => options.ServiceName = "Filum");

builder.Services.Configure<FilumOptions>(builder.Configuration.GetSection(FilumOptions.SectionName));
builder.Services.AddSingleton(sp => sp.GetRequiredService<IOptions<FilumOptions>>().Value);
builder.Services.AddSingleton(TimeProvider.System);

// Configuration is needed before the container exists - Kestrel has to be handed the
// certificate while the listener is still being built.
var options = builder.Configuration.GetSection(FilumOptions.SectionName).Get<FilumOptions>() ?? new FilumOptions();
var backupRoot = FilumPaths.ResolveRoot(options);
var configDirectory = FilumPaths.ResolveConfigDirectory(options);
var certificates = CertificateStore.LoadOrCreate(configDirectory);

builder.Services.AddSingleton(certificates);
builder.Services.AddSingleton(new StoragePaths(backupRoot));
builder.Services.AddSingleton<DeviceRegistry>();
builder.Services.AddSingleton<SpacePolicy>();
builder.Services.AddSingleton<VersionStore>();
builder.Services.AddSingleton<ManifestResolver>();
builder.Services.AddSingleton<IntegrityLedger>();
builder.Services.AddSingleton<TransferStore>();
builder.Services.AddSingleton<BundleReader>();
builder.Services.AddSingleton<VerifyService>();
builder.Services.AddSingleton<OrphanReporter>();
builder.Services.AddSingleton<DeviceStats>();
builder.Services.AddSingleton<PairingService>();
builder.Services.AddSingleton<PairingRateLimiter>();
builder.Services.AddSingleton<VerifyRateLimiter>();
builder.Services.AddSingleton<IClientCertificateProvider, ConnectionClientCertificateProvider>();
builder.Services.AddSingleton<AdminService>();

// Local network advertising. A convenience, not a precondition: when multicast
// does not get through, the phone still finds the server by its stored addresses (§4.2).
builder.Services.AddSingleton(MdnsNetwork.System);
builder.Services.AddSingleton<MdnsAdvertiser>();
builder.Services.AddHostedService(sp => sp.GetRequiredService<MdnsAdvertiser>());

// The server panel. Server-side Blazor, because the state lives here anyway and, being
// reached from loopback only, the channel's latency is imperceptible.
builder.Services.AddRazorComponents().AddInteractiveServerComponents();

builder.WebHost.ConfigureKestrel(kestrel =>
{
    // Transfers run to many gigabytes, while the default request body limit is 30 MB.
    // The protection against excess is X-Filum-Size plus the bounded copy in TransferStore,
    // not a transport limit.
    kestrel.Limits.MaxRequestBodySize = null;

    // A large file goes up in one HTTP/2 stream, and the phone may have no more of it in
    // flight - sent, but not yet read by the server and acknowledged - than the flow-control
    // window. Kestrel's defaults, 768 KB a stream and 1 MB a connection, cover some 25 ms of
    // a transfer at 30 MB/s, so any delay in the network or in the server's reading stalls
    // the phone. On the test phone a single 16 MB file went 1.4 to 2.4 times slower with them
    // than with these windows (docs/MEASUREMENTS.md §6). The cost is memory: a connection may
    // hold up to 32 MB that the server has not read yet.
    kestrel.Limits.Http2.InitialStreamWindowSize = 8 * 1024 * 1024;
    kestrel.Limits.Http2.InitialConnectionWindowSize = 32 * 1024 * 1024;

    kestrel.Listen(IPAddress.Parse(options.Bind), options.Port, listen =>
        listen.UseHttps(https => ServerTls.Configure(https, certificates.Certificate)));
});

var app = builder.Build();

app.UseMiddleware<DeviceAuthenticationMiddleware>();

app.UseStaticFiles();

// Required by Blazor's interactive components. The panel is loopback-only anyway, but
// this safeguard costs one line and guards against a request triggered by another page
// open in the same browser.
app.UseAntiforgery();

app.MapFilumApi();
app.MapRazorComponents<App>().AddInteractiveServerRenderMode();

app.Logger.LogInformation("Filum: backup directory {Root}", backupRoot);
app.Logger.LogInformation("Filum: certificate {Path}", certificates.Path);
app.Logger.LogInformation("Filum: server key fingerprint {Pin}", certificates.Pin);
app.Logger.LogInformation("Filum: listening on https://{Bind}:{Port}", options.Bind, options.Port);

var known = app.Services.GetRequiredService<DeviceRegistry>().All();
app.Logger.LogInformation("Filum: paired devices: {Count}", known.Count);
if (known.Count == 0)
{
    app.Logger.LogInformation(
        "Filum: to pair a phone, open the panel at https://127.0.0.1:{Port}/pairing", options.Port);
}

app.Run();

/// <summary>Directory resolution, shared by server startup and the tests.</summary>
public static class FilumPaths
{
    public static string ResolveRoot(FilumOptions options)
    {
        var root = string.IsNullOrWhiteSpace(options.Root)
            ? Path.Combine(LocalAppData(), "Filum", "backup")
            : options.Root;

        Directory.CreateDirectory(LongPath.Extended(root));
        return root;
    }

    /// <summary>
    /// The directory for the server's private key. Deliberately OUTSIDE the backup directory: that gets
    /// copied to another disk or restored from a copy, so the key would travel with the data.
    /// </summary>
    public static string ResolveConfigDirectory(FilumOptions options) =>
        string.IsNullOrWhiteSpace(options.ConfigDirectory)
            ? Path.Combine(LocalAppData(), "Filum")
            : options.ConfigDirectory;

    private static string LocalAppData() =>
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
}

/// <summary>Visible to WebApplicationFactory in the integration tests.</summary>
public partial class Program;
