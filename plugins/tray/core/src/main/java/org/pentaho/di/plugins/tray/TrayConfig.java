/*! ******************************************************************************
 *
 * Pentaho Data Integration
 *
 * Copyright (C) 2026 by Hitachi Vantara : http://www.pentaho.com
 *
 *******************************************************************************
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 ******************************************************************************/

package org.pentaho.di.plugins.tray;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import org.pentaho.di.cluster.SlaveServer;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.encryption.Encr;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.util.Utils;

/**
 * Resolved settings for registering this Carte with Tray, the worker registry.
 * <p>
 * Each value comes from, in order of precedence: an environment variable ({@code TRAY_*}), the {@code <tray>} block of
 * carte-config.xml, then a default. The feature is off unless a Tray URL is set somewhere, so existing installs see no
 * change.
 * <p>
 * Instances are immutable. {@link #toString()} never includes the token.
 */
public final class TrayConfig {

  public static final String ENV_ENABLED = "TRAY_ENABLED";
  public static final String ENV_URL = "TRAY_URL";
  public static final String ENV_TOKEN = "TRAY_TOKEN";
  public static final String ENV_ADVERTISED_URL = "TRAY_ADVERTISED_URL";
  public static final String ENV_WORKER_ID = "TRAY_WORKER_ID";
  public static final String ENV_WORKER_SECRET = "TRAY_WORKER_SECRET";
  public static final String ENV_SLOTS = "TRAY_SLOTS";
  public static final String ENV_LABELS = "TRAY_LABELS";
  public static final String ENV_HEARTBEAT_SECONDS = "TRAY_HEARTBEAT_SECONDS";
  public static final String ENV_FAIL_ON_ERROR = "TRAY_FAIL_ON_ERROR";
  public static final String ENV_LOG_ALLOW_HTTP = "TRAY_LOG_ALLOW_HTTP";
  public static final String ENV_SHUTDOWN_WAIT_SECONDS = "TRAY_SHUTDOWN_WAIT_SECONDS";

  public static final String ENV_SERVER_RUNS_ONLY = "TRAY_SERVER_RUNS_ONLY";
  public static final String ENV_PENTAHO_SERVERS = "TRAY_PENTAHO_SERVERS";

  public static final int DEFAULT_HEARTBEAT_SECONDS = 15;

  /** Same rule as the Tray API's workerId. */
  static final Pattern WORKER_ID = Pattern.compile( "^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$" );

  private static final TrayConfig DISABLED =
    new TrayConfig( false, null, null, null, null, null, 0, Collections.emptyMap(), DEFAULT_HEARTBEAT_SECONDS, false, false, 0,
      false, List.of() );

  private final boolean enabled;
  private final String url;
  private final String token;
  private final String advertisedUrl;
  private final String workerId;
  private final String workerSecret;
  private final int slots;
  private final Map<String, String> labels;
  private final int heartbeatSeconds;
  private final boolean failOnError;
  private final boolean logAllowHttp;
  private final int shutdownWaitSeconds;
  private final boolean serverRunsOnly;
  private final List<String> pentahoServers;

  private TrayConfig( boolean enabled, String url, String token, String advertisedUrl, String workerId,
                      String workerSecret, int slots, Map<String, String> labels, int heartbeatSeconds,
                      boolean failOnError, boolean logAllowHttp, int shutdownWaitSeconds,
                      boolean serverRunsOnly, List<String> pentahoServers ) {
    this.enabled = enabled;
    this.url = url;
    this.token = token;
    this.advertisedUrl = advertisedUrl;
    this.workerId = workerId;
    this.workerSecret = workerSecret;
    this.slots = slots;
    this.labels = labels;
    this.heartbeatSeconds = heartbeatSeconds;
    this.failOnError = failOnError;
    this.logAllowHttp = logAllowHttp;
    this.shutdownWaitSeconds = shutdownWaitSeconds;
    this.serverRunsOnly = serverRunsOnly;
    this.pentahoServers = pentahoServers;
  }

  /** The same, registering in the background whatever fail_on_error says: for registering again after a restart. */
  TrayConfig inBackground() {
    return !failOnError ? this : new TrayConfig( enabled, url, token, advertisedUrl, workerId, workerSecret, slots,
      labels, heartbeatSeconds, false, logAllowHttp, shutdownWaitSeconds, serverRunsOnly, pentahoServers );
  }

  /** The config of a Carte that doesn't register with Tray. */
  public static TrayConfig disabled() {
    return DISABLED;
  }

  /**
   * Resolves the Tray settings for a Carte.
   *
   * @param env         environment variables, normally {@code System.getenv()}
   * @param xml         the {@code <tray>} block of carte-config.xml; may be empty
   * @param slaveServer this Carte's own slave server, for the default advertised URL; may be null
   * @param workerIds   where a generated worker id is kept between restarts
   * @return the resolved config, or {@link #disabled()} when no Tray URL is set or {@code enabled} is N
   * @throws KettleException listing every invalid setting, when Tray is enabled but misconfigured
   */
  public static TrayConfig resolve( Map<String, String> env, TraySettings xml, SlaveServer slaveServer,
                                    TrayWorkerIdStore workerIds ) throws KettleException {
    TraySettings file = xml == null ? new TraySettings() : xml;
    Map<String, String> vars = env == null ? Collections.emptyMap() : env;

    String url = pick( vars.get( ENV_URL ), file.getUrl() );
    String enabledValue = pick( vars.get( ENV_ENABLED ), file.getEnabled() );
    List<String> problems = new ArrayList<>();

    boolean enabled;
    if ( enabledValue == null ) {
      enabled = url != null;
    } else {
      enabled = parseBoolean( enabledValue, "enabled", problems );
      if ( enabled && url == null ) {
        problems.add( "enabled is Y but no Tray url is set (<url> or " + ENV_URL + ")" );
      }
    }
    if ( !enabled && problems.isEmpty() ) {
      return DISABLED;
    }

    if ( url != null ) {
      checkHttpUrl( url, "url", problems );
      url = stripTrailingSlash( url );
    }

    String rawToken = pick( vars.get( ENV_TOKEN ), file.getToken() );
    String token = null;
    if ( rawToken == null ) {
      problems.add( "no registration token is set (<token> or " + ENV_TOKEN + ")" );
    } else {
      token = Encr.decryptPasswordOptionallyEncrypted( rawToken );
      if ( Utils.isEmpty( token ) ) {
        problems.add( "the registration token is empty" );
      }
    }

    String advertisedUrl = pick( vars.get( ENV_ADVERTISED_URL ), file.getAdvertisedUrl() );
    if ( advertisedUrl == null ) {
      advertisedUrl = defaultAdvertisedUrl( slaveServer );
      if ( advertisedUrl == null ) {
        problems.add( "no advertised_url is set and this Carte has no hostname and port to build one from" );
      }
    }
    if ( advertisedUrl != null ) {
      checkHttpUrl( advertisedUrl, "advertised_url", problems );
      advertisedUrl = stripTrailingSlash( advertisedUrl );
    }

    String workerId = pick( vars.get( ENV_WORKER_ID ), file.getWorkerId() );
    if ( workerId != null && !WORKER_ID.matcher( workerId ).matches() ) {
      problems.add( "worker_id '" + workerId + "' must be 1-128 letters, digits, '.', '_' or '-', starting with a "
        + "letter or digit" );
    }

    String rawSecret = pick( vars.get( ENV_WORKER_SECRET ), file.getWorkerSecret() );
    String workerSecret = rawSecret == null ? null : Encr.decryptPasswordOptionallyEncrypted( rawSecret );
    if ( workerSecret != null && ( workerSecret.length() < 16 || workerSecret.length() > 256 ) ) {
      problems.add( "worker_secret must be 16 to 256 characters" );
    }

    int slots = parsePositiveInt( pick( vars.get( ENV_SLOTS ), file.getSlots() ), "slots",
      Runtime.getRuntime().availableProcessors(), problems );
    int heartbeatSeconds = parsePositiveInt(
      pick( vars.get( ENV_HEARTBEAT_SECONDS ), file.getHeartbeatSeconds() ),
      "heartbeat_seconds", DEFAULT_HEARTBEAT_SECONDS, problems );
    Map<String, String> labels = parseLabels( pick( vars.get( ENV_LABELS ), file.getLabels() ),
      problems );
    String failValue = pick( vars.get( ENV_FAIL_ON_ERROR ), file.getFailOnError() );
    boolean failOnError = failValue != null && parseBoolean( failValue, "fail_on_error", problems );
    String logHttpValue = pick( vars.get( ENV_LOG_ALLOW_HTTP ), file.getLogAllowHttp() );
    boolean logAllowHttp = logHttpValue != null && parseBoolean( logHttpValue, "log_allow_http", problems );
    String waitValue = pick( vars.get( ENV_SHUTDOWN_WAIT_SECONDS ), file.getShutdownWaitSeconds() );
    int shutdownWaitSeconds = "0".equals( waitValue ) ? 0 : parsePositiveInt( waitValue, "shutdown_wait_seconds", 0, problems );

    String onlyValue = pick( vars.get( ENV_SERVER_RUNS_ONLY ), file.getServerRunsOnly() );
    boolean serverRunsOnly = onlyValue != null && parseBoolean( onlyValue, "server_runs_only", problems );
    List<String> pentahoServers =
      parseServers( pick( vars.get( ENV_PENTAHO_SERVERS ), file.getPentahoServers() ), problems );
    if ( serverRunsOnly ) {
      if ( pentahoServers.isEmpty() ) {
        problems.add( "server_runs_only is Y but pentaho_servers names no server" );
      }
      if ( url != null && !isPrivate( url ) ) {
        problems.add( "server_runs_only needs an https url for Tray, or one on this machine" );
      }
      if ( advertisedUrl != null && !isPrivate( advertisedUrl ) ) {
        problems.add( "server_runs_only needs an https advertised_url, or one on this machine" );
      }
    }

    if ( !problems.isEmpty() ) {
      throw new KettleException( "Invalid Tray configuration: " + String.join( "; ", problems ) );
    }

    // Only now, with everything valid, touch the disk for a generated id.
    if ( workerId == null ) {
      workerId = workerIds.getOrCreate();
    }
    return new TrayConfig( true, url, token, advertisedUrl, workerId, workerSecret, slots, labels, heartbeatSeconds,
      failOnError, logAllowHttp, shutdownWaitSeconds, serverRunsOnly, pentahoServers );
  }

  /** Resolves against this process's environment and the worker id file in {@code $KETTLE_HOME/.kettle}. */
  public static TrayConfig resolve( TraySettings xml, SlaveServer slaveServer ) throws KettleException {
    return resolve( System.getenv(), xml, slaveServer, TrayWorkerIdStore.inKettleHome() );
  }

  /** The first non-blank value, trimmed, or null. */
  private static String pick( String... values ) {
    for ( String v : values ) {
      if ( v != null && !v.trim().isEmpty() ) {
        return v.trim();
      }
    }
    return null;
  }

  private static boolean parseBoolean( String value, String name, List<String> problems ) {
    String v = value.toUpperCase( Locale.ROOT );
    if ( v.equals( "Y" ) || v.equals( "YES" ) || v.equals( "TRUE" ) ) {
      return true;
    }
    if ( v.equals( "N" ) || v.equals( "NO" ) || v.equals( "FALSE" ) ) {
      return false;
    }
    problems.add( name + " must be Y or N, not '" + value + "'" );
    return false;
  }

  private static int parsePositiveInt( String value, String name, int defaultValue, List<String> problems ) {
    if ( value == null ) {
      return defaultValue;
    }
    try {
      int n = Integer.parseInt( value );
      if ( n >= 1 ) {
        return n;
      }
    } catch ( NumberFormatException e ) {
      // reported below
    }
    problems.add( name + " must be a whole number of at least 1, not '" + value + "'" );
    return defaultValue;
  }

  /** Parses {@code region=eu-west,tier=heavy}. */
  static Map<String, String> parseLabels( String value, List<String> problems ) {
    Map<String, String> labels = new LinkedHashMap<>();
    if ( value == null ) {
      return Collections.unmodifiableMap( labels );
    }
    for ( String pair : value.split( "," ) ) {
      String p = pair.trim();
      if ( p.isEmpty() ) {
        continue;
      }
      int eq = p.indexOf( '=' );
      if ( eq <= 0 ) {
        problems.add( "label '" + p + "' must look like key=value" );
        continue;
      }
      labels.put( p.substring( 0, eq ).trim(), p.substring( eq + 1 ).trim() );
    }
    return Collections.unmodifiableMap( labels );
  }

  private static void checkHttpUrl( String value, String name, List<String> problems ) {
    try {
      URI uri = new URI( value );
      String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase( Locale.ROOT );
      if ( ( !scheme.equals( "http" ) && !scheme.equals( "https" ) ) || Utils.isEmpty( uri.getHost() ) ) {
        problems.add( name + " must be an http or https URL with a host, not '" + value + "'" );
      }
    } catch ( URISyntaxException e ) {
      problems.add( name + " is not a valid URL: '" + value + "'" );
    }
  }

  /** {@code https://one/pentaho,https://two/pentaho}: the servers this worker fetches runs from, and no other. */
  static List<String> parseServers( String value, List<String> problems ) {
    List<String> servers = new ArrayList<>();
    for ( String part : value == null ? new String[0] : value.split( "," ) ) {
      String server = part.trim();
      if ( server.isEmpty() ) {
        continue;
      }
      int before = problems.size();
      checkHttpUrl( server, "pentaho_servers", problems );
      if ( problems.size() > before ) {
        continue;
      }
      URI uri = URI.create( server );
      if ( uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null ) {
        problems.add( "pentaho_servers must look like https://host:port/pentaho, without a login, ? or #" );
      } else if ( !isPrivate( server ) ) {
        problems.add( "pentaho_servers must be https, or on this machine, not '" + server + "'" );
      } else {
        servers.add( server.replaceAll( "/+$", "" ) );
      }
    }
    return Collections.unmodifiableList( servers );
  }

  /** https, or a loopback address. Of names only localhost counts; nothing is looked up. */
  static boolean isPrivate( String url ) {
    try {
      URI uri = new URI( url );
      if ( "https".equalsIgnoreCase( uri.getScheme() ) ) {
        return true;
      }
      String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase( Locale.ROOT );
      return host.equals( "localhost" ) || host.equals( "[::1]" ) || host.matches( "127(\\.\\d{1,3}){3}" );
    } catch ( URISyntaxException e ) {
      return false;
    }
  }

  private static String stripTrailingSlash( String url ) {
    return url.endsWith( "/" ) ? url.substring( 0, url.length() - 1 ) : url;
  }

  /**
   * {@code http(s)://<hostname>:<port>} from this Carte's own settings. A wildcard bind address (0.0.0.0, ::) is
   * replaced by this machine's host name, since Tray can't dial a wildcard.
   */
  static String defaultAdvertisedUrl( SlaveServer slaveServer ) {
    if ( slaveServer == null || Utils.isEmpty( slaveServer.getHostname() ) || Utils.isEmpty( slaveServer.getPort() ) ) {
      return null;
    }
    String host = slaveServer.getHostname().trim();
    if ( host.equals( "0.0.0.0" ) || host.equals( "::" ) || host.equals( "[::]" ) ) {
      host = Const.getHostname();
    }
    if ( host.contains( ":" ) && !host.startsWith( "[" ) ) {
      host = "[" + host + "]";
    }
    return ( slaveServer.isSslMode() ? "https" : "http" ) + "://" + host + ":" + slaveServer.getPort().trim();
  }

  /** True when this Carte should register with Tray. */
  public boolean isEnabled() {
    return enabled;
  }

  /** Tray base URL, without a trailing slash, e.g. {@code https://tray.internal:8443}. */
  public String getUrl() {
    return url;
  }

  /** The decrypted registration token. Never log it. */
  public String getToken() {
    return token;
  }

  /** The address Tray dials back, without a trailing slash. */
  public String getAdvertisedUrl() {
    return advertisedUrl;
  }

  public String getWorkerId() {
    return workerId;
  }

  /** The secret the operator set for this worker, or null when Tray issues one. Never log it. */
  public String getWorkerSecret() {
    return workerSecret;
  }

  public int getSlots() {
    return slots;
  }

  /** Read-only. */
  public Map<String, String> getLabels() {
    return labels;
  }

  /** The interval to start with; Tray may change it in each reply. */
  public int getHeartbeatSeconds() {
    return heartbeatSeconds;
  }

  /** True makes Carte exit when the first registration fails. */
  public boolean isFailOnError() {
    return failOnError;
  }

  /** True lets {@code trayLog} answer over plain http, where the log can be read on the way (CWDI-230). */
  public boolean isLogAllowHttp() {
    return logAllowHttp;
  }

  /**
   * How long this Carte lets running work finish when it is told to stop (CWDI-181); 0, the default, stops at once.
   * See {@link GracefulStop}.
   */
  public int getShutdownWaitSeconds() {
    return shutdownWaitSeconds;
  }

  /** True: this worker takes only runs of the Pentaho Server, and refuses a job from a file or a repository. */
  public boolean isServerRunsOnly() {
    return serverRunsOnly;
  }

  /** The servers this worker fetches runs from, without a trailing slash. Read-only. */
  public List<String> getPentahoServers() {
    return pentahoServers;
  }

  /** Whether Tray can fetch run logs at the advertised address: it's https, or http is allowed. */
  public boolean isRunLogServed() {
    return enabled && ( logAllowHttp || advertisedUrl.toLowerCase( Locale.ROOT ).startsWith( "https://" ) );
  }

  @Override
  public String toString() {
    if ( !enabled ) {
      return "TrayConfig[disabled]";
    }
    return "TrayConfig[url=" + url + ", workerId=" + workerId + ", advertisedUrl=" + advertisedUrl + ", slots="
      + slots + ", labels=" + labels + ", heartbeatSeconds=" + heartbeatSeconds + ", failOnError=" + failOnError
      + ", logAllowHttp=" + logAllowHttp + ", shutdownWaitSeconds=" + shutdownWaitSeconds
      + ", serverRunsOnly=" + serverRunsOnly + ", pentahoServers=" + pentahoServers + ", token=" + ( token == null ? "none" : "****" ) + ", workerSecret=" + ( workerSecret == null ? "issued by Tray"
      : "****" ) + "]";
  }
}
