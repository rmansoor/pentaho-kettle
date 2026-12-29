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

package org.pentaho.di.engine.configuration.impl;

import org.pentaho.di.core.service.PluginServiceLoader;
import org.pentaho.di.engine.configuration.api.CheckedMetaStoreSupplier;
import org.pentaho.metastore.api.exceptions.MetaStoreException;
import org.pentaho.metastore.locator.api.MetastoreLocator;

import java.util.Collection;

/** {@link CheckedMetaStoreSupplier}s backed by a {@link MetastoreLocator}, the way PDI 10.1 finds its metastore. */
public final class LocatorMetaStoreSupplier {

  private LocatorMetaStoreSupplier() {
  }

  /** @return a supplier that asks {@code locator} for the current metastore */
  public static CheckedMetaStoreSupplier of( MetastoreLocator locator ) {
    return () -> {
      if ( locator == null ) {
        throw new MetaStoreException( "No MetastoreLocator is available" );
      }
      return locator.getMetastore();
    };
  }

  /** @return a supplier that uses the first {@link MetastoreLocator} service, looked up when first needed */
  public static CheckedMetaStoreSupplier fromServices() {
    return new CheckedMetaStoreSupplier() {
      private MetastoreLocator locator;

      @Override
      public synchronized org.pentaho.metastore.api.IMetaStore get() throws MetaStoreException {
        if ( locator == null ) {
          try {
            Collection<MetastoreLocator> locators = PluginServiceLoader.loadServices( MetastoreLocator.class );
            locator = locators.stream().findFirst().orElse( null );
          } catch ( Exception e ) {
            throw new MetaStoreException( "Error getting MetastoreLocator", e );
          }
        }
        return of( locator ).get();
      }
    };
  }
}
