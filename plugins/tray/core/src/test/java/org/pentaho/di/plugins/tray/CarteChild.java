/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import java.util.Map;

import org.pentaho.di.www.Carte;
import org.pentaho.di.www.CarteSingleton;

/** A real Carte in its own JVM for {@link SigtermCarteTest}. Starts one run itself, so the test needs no Carte login. */
public final class CarteChild {

  private CarteChild() {
  }

  /** @param args carte-config.xml, job or trans, its file, KTR, OUT_FILE */
  public static void main( String[] args ) throws Exception {
    Thread starter = new Thread( () -> {
      try {
        while ( TrayCarte.running() == null || TrayCarte.running().getState() != TrayRegistrationService.State.REGISTERED ) {
          Thread.sleep( 50 );
        }
        CarteSingleton carte = CarteSingleton.getInstance();
        TrayRunRequest run = TrayRunRequest.parse( new com.fasterxml.jackson.databind.ObjectMapper().valueToTree( Map.of(
          "trayJobId", "6f1c2d7e-0001-4a1b-8c2d-000000000181", "kind", args[1],
          "source", Map.of( "type", "file", "path", args[2] ), "parameters", Map.of(),
          "variables", Map.of( "KTR", args[3], "OUT_FILE", args[4] ) ) ) );
        new KettleRunStarter( carte.getTransformationMap(), carte.getJobMap(), carte.getSocketRepository(),
          ( job, id ) -> null ).start( run );
        System.out.println( "CHILD run started" );
      } catch ( Exception e ) {
        e.printStackTrace();
        Runtime.getRuntime().halt( 3 );
      }
    }, "child-starter" );
    starter.setDaemon( true );
    starter.start();
    Carte.main( new String[] { args[0] } );
  }
}
