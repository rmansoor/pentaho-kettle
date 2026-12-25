/*! ******************************************************************************
 *
 * Pentaho Data Integration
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

package org.pentaho.di.ui.spoon.pluginmanager;

import java.util.Iterator;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;

/**
 * The license state of a plugin, for the Plugin Manager window's license column (CWDI-363). It must match the banner in
 * the plugin's own dialogs (CWDI-164), which reads the shared license library's {@code inspectEntitlement}.
 *
 * <p>The window doesn't depend on that library. It looks for an implementation at run time with {@link ServiceLoader};
 * wiring the library in is the follow-up CWDI-447. Without one, every plugin that needs a license shows
 * {@link State#NO_LICENSING}.
 */
public interface PluginLicenseStates {

  /** The states the banner shows, plus the two the window needs on its own. */
  enum State {
    /** The plugin's manifest says it needs no license ({@code license: none}), or names none. */
    NOT_NEEDED,
    /** This PDI has no plugin licensing (no license library), so the state can't be known. */
    NO_LICENSING,
    NOT_LICENSED,
    TRIAL,
    /** Licensed, ending within 30 days. */
    ENDING,
    LICENSED
  }

  /** The state for a manifest's license id (never {@code null} or {@code none}). */
  State stateOf( String licenseId );

  /** The state of a plugin whose manifest names {@code licenseId}. */
  static State of( PluginLicenseStates states, String licenseId ) {
    if ( licenseId == null || licenseId.isBlank() || "none".equals( licenseId ) ) {
      return State.NOT_NEEDED;
    }
    State s = states == null ? null : states.stateOf( licenseId );
    return s == null ? State.NO_LICENSING : s;
  }

  /** The first implementation on the class path, or one that answers {@link State#NO_LICENSING}. */
  static PluginLicenseStates find( ClassLoader loader ) {
    try {
      Iterator<PluginLicenseStates> it = ServiceLoader.load( PluginLicenseStates.class, loader ).iterator();
      if ( it.hasNext() ) {
        return it.next();
      }
    } catch ( ServiceConfigurationError | RuntimeException e ) {
      // a broken provider counts as none: the window still opens
    }
    return id -> State.NO_LICENSING;
  }
}
