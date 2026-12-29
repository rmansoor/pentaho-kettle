// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data

package org.pentaho.di.ui.repository;

import org.pentaho.di.ui.repository.repositoryexplorer.model.UIRepositoryObject;

/**
 * Payload of the {@code AfterDeleteRepositoryObject} extension point: the repository object that is being deleted.
 */
public class RepositoryExtension {
  private UIRepositoryObject repositoryObject;

  public RepositoryExtension( UIRepositoryObject repositoryObject ) {
    this.repositoryObject = repositoryObject;
  }

  public UIRepositoryObject getRepositoryObject() {
    return repositoryObject;
  }

  public void setRepositoryObject( UIRepositoryObject repositoryObject ) {
    this.repositoryObject = repositoryObject;
  }
}
