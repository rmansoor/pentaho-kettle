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

import org.pentaho.di.core.xml.XMLHandler;
import org.w3c.dom.Node;

/**
 * Raw, unvalidated Tray settings from the {@code <tray>} block of carte-config.xml. Any value may be null.
 * {@link TrayConfig#resolve} merges them with the environment and validates.
 *
 * <pre>
 * &lt;tray&gt;
 *   &lt;enabled&gt;Y&lt;/enabled&gt;
 *   &lt;url&gt;https://tray.internal:8443&lt;/url&gt;
 *   &lt;token&gt;Encrypted 2be98afc86aa7f2e4cb79ce10df90acde&lt;/token&gt;
 *   &lt;advertised_url&gt;https://worker-01.internal:8081&lt;/advertised_url&gt;
 *   &lt;worker_id&gt;worker-01&lt;/worker_id&gt;
 *   &lt;slots&gt;4&lt;/slots&gt;
 *   &lt;labels&gt;region=eu-west,tier=heavy&lt;/labels&gt;
 *   &lt;heartbeat_seconds&gt;15&lt;/heartbeat_seconds&gt;
 *   &lt;fail_on_error&gt;N&lt;/fail_on_error&gt;
 *   &lt;log_allow_http&gt;N&lt;/log_allow_http&gt;
 *   &lt;shutdown_wait_seconds&gt;600&lt;/shutdown_wait_seconds&gt;
 *   &lt;server_runs_only&gt;N&lt;/server_runs_only&gt;
 *   &lt;pentaho_servers&gt;https://pentaho.internal:8443/pentaho&lt;/pentaho_servers&gt;
 * &lt;/tray&gt;
 * </pre>
 */
public class TraySettings {

  public static final String XML_TAG = "tray";
  public static final String TAG_ENABLED = "enabled";
  public static final String TAG_URL = "url";
  public static final String TAG_TOKEN = "token";
  public static final String TAG_ADVERTISED_URL = "advertised_url";
  public static final String TAG_WORKER_ID = "worker_id";
  public static final String TAG_WORKER_SECRET = "worker_secret";
  public static final String TAG_SLOTS = "slots";
  public static final String TAG_LABELS = "labels";
  public static final String TAG_HEARTBEAT_SECONDS = "heartbeat_seconds";
  public static final String TAG_FAIL_ON_ERROR = "fail_on_error";
  public static final String TAG_LOG_ALLOW_HTTP = "log_allow_http";
  public static final String TAG_SHUTDOWN_WAIT_SECONDS = "shutdown_wait_seconds";
  public static final String TAG_SERVER_RUNS_ONLY = "server_runs_only";
  public static final String TAG_PENTAHO_SERVERS = "pentaho_servers";

  private String enabled;
  private String url;
  private String token;
  private String advertisedUrl;
  private String workerId;
  private String workerSecret;
  private String slots;
  private String labels;
  private String heartbeatSeconds;
  private String failOnError;
  private String logAllowHttp;
  private String shutdownWaitSeconds;
  private String serverRunsOnly;
  private String pentahoServers;

  public TraySettings() {
  }

  /** Reads a {@code <tray>} node; a null node gives empty settings. */
  public static TraySettings fromXml( Node trayNode ) {
    TraySettings s = new TraySettings();
    if ( trayNode == null ) {
      return s;
    }
    s.enabled = XMLHandler.getTagValue( trayNode, TAG_ENABLED );
    s.url = XMLHandler.getTagValue( trayNode, TAG_URL );
    s.token = XMLHandler.getTagValue( trayNode, TAG_TOKEN );
    s.advertisedUrl = XMLHandler.getTagValue( trayNode, TAG_ADVERTISED_URL );
    s.workerId = XMLHandler.getTagValue( trayNode, TAG_WORKER_ID );
    s.workerSecret = XMLHandler.getTagValue( trayNode, TAG_WORKER_SECRET );
    s.slots = XMLHandler.getTagValue( trayNode, TAG_SLOTS );
    s.labels = XMLHandler.getTagValue( trayNode, TAG_LABELS );
    s.heartbeatSeconds = XMLHandler.getTagValue( trayNode, TAG_HEARTBEAT_SECONDS );
    s.failOnError = XMLHandler.getTagValue( trayNode, TAG_FAIL_ON_ERROR );
    s.logAllowHttp = XMLHandler.getTagValue( trayNode, TAG_LOG_ALLOW_HTTP );
    s.shutdownWaitSeconds = XMLHandler.getTagValue( trayNode, TAG_SHUTDOWN_WAIT_SECONDS );
    s.serverRunsOnly = XMLHandler.getTagValue( trayNode, TAG_SERVER_RUNS_ONLY );
    s.pentahoServers = XMLHandler.getTagValue( trayNode, TAG_PENTAHO_SERVERS );
    return s;
  }

  /** True when no value is set. */
  public boolean isEmpty() {
    return enabled == null && url == null && token == null && advertisedUrl == null && workerId == null && workerSecret == null
      && slots == null && labels == null && heartbeatSeconds == null && failOnError == null && logAllowHttp == null
      && shutdownWaitSeconds == null && serverRunsOnly == null && pentahoServers == null;
  }

  public String getEnabled() {
    return enabled;
  }

  public void setEnabled( String enabled ) {
    this.enabled = enabled;
  }

  public String getUrl() {
    return url;
  }

  public void setUrl( String url ) {
    this.url = url;
  }

  /** As configured: plain, or in Kettle's {@code Encrypted ...} form. */
  public String getToken() {
    return token;
  }

  public void setToken( String token ) {
    this.token = token;
  }

  public String getAdvertisedUrl() {
    return advertisedUrl;
  }

  public void setAdvertisedUrl( String advertisedUrl ) {
    this.advertisedUrl = advertisedUrl;
  }

  public String getWorkerId() {
    return workerId;
  }

  public void setWorkerId( String workerId ) {
    this.workerId = workerId;
  }

  /** As configured: plain, or in Kettle's {@code Encrypted ...} form. */
  public String getWorkerSecret() {
    return workerSecret;
  }

  public void setWorkerSecret( String workerSecret ) {
    this.workerSecret = workerSecret;
  }

  public String getSlots() {
    return slots;
  }

  public void setSlots( String slots ) {
    this.slots = slots;
  }

  public String getLabels() {
    return labels;
  }

  public void setLabels( String labels ) {
    this.labels = labels;
  }

  public String getHeartbeatSeconds() {
    return heartbeatSeconds;
  }

  public void setHeartbeatSeconds( String heartbeatSeconds ) {
    this.heartbeatSeconds = heartbeatSeconds;
  }

  public String getFailOnError() {
    return failOnError;
  }

  public void setFailOnError( String failOnError ) {
    this.failOnError = failOnError;
  }

  public String getLogAllowHttp() {
    return logAllowHttp;
  }

  public void setLogAllowHttp( String logAllowHttp ) {
    this.logAllowHttp = logAllowHttp;
  }

  public String getShutdownWaitSeconds() {
    return shutdownWaitSeconds;
  }

  public void setShutdownWaitSeconds( String shutdownWaitSeconds ) {
    this.shutdownWaitSeconds = shutdownWaitSeconds;
  }

  public String getServerRunsOnly() {
    return serverRunsOnly;
  }

  public void setServerRunsOnly( String serverRunsOnly ) {
    this.serverRunsOnly = serverRunsOnly;
  }

  /** Addresses, separated by commas. */
  public String getPentahoServers() {
    return pentahoServers;
  }

  public void setPentahoServers( String pentahoServers ) {
    this.pentahoServers = pentahoServers;
  }
}
