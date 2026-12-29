// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data

package org.pentaho.di.ui.repository;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.mockito.Mockito.mock;

import org.junit.Test;
import org.pentaho.di.ui.repository.repositoryexplorer.model.UIRepositoryObject;

public class RepositoryExtensionTest {

  @Test
  public void constructorValueIsReturned() {
    UIRepositoryObject object = mock( UIRepositoryObject.class );
    assertSame( object, new RepositoryExtension( object ).getRepositoryObject() );
  }

  @Test
  public void setterReplacesValue() {
    RepositoryExtension extension = new RepositoryExtension( null );
    assertNull( extension.getRepositoryObject() );
    UIRepositoryObject object = mock( UIRepositoryObject.class );
    extension.setRepositoryObject( object );
    assertSame( object, extension.getRepositoryObject() );
  }
}
