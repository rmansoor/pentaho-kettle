/*! ******************************************************************************
 *
 * Pentaho
 *
 * Copyright (C) 2026 by Pentaho Canada Inc. : http://www.pentaho.com
 *
 * Use of this software is governed by the Business Source License included
 * in the LICENSE.TXT file.
 *
 * Change Date: 2030-06-15
 ******************************************************************************/

package org.pentaho.di.plugins.helixvfs;

import org.pentaho.di.connections.ConnectionManager;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.LogLevel;
import org.pentaho.di.core.row.ValueMetaInterface;
import org.pentaho.di.core.vfs.KettleVFS;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransHopMeta;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.steps.file.BaseFileField;
import org.pentaho.di.trans.steps.fileinput.text.TextFileInputMeta;
import org.pentaho.di.trans.steps.textfileoutput.TextFileField;
import org.pentaho.di.trans.steps.textfileoutput.TextFileOutputMeta;
import org.pentaho.di.metastore.MetaStoreConst;

import java.util.Map;

/** Test helpers: PDI with the plugin started on a memory metastore, and a CSV-in, CSV-out transformation. */
final class Pipelines {

  private static boolean started;
  /** The folder of the test's connection store (PENTAHO_METASTORE_FOLDER). */
  static java.nio.file.Path metastore;

  private Pipelines() {
  }

  /** Starts PDI once, with an empty connection store in a temporary folder, and mounts vfsc:// as the plugin does. */
  static synchronized ConnectionManager start() throws Exception {
    if ( !started ) {
      // PDI's own default connection store (as Pan, Kitchen and Carte use it; a run resets the connection manager to
      // it), in a folder of the test's instead of the user's ~/.pentaho
      metastore = java.nio.file.Files.createTempDirectory( "helixvfs-metastore" );
      System.setProperty( Const.PENTAHO_METASTORE_FOLDER, metastore.toString() );
      // PDI's own encoder stays the default; the AES encoder is registered too, for the tests that turn it on
      System.setProperty( Const.KETTLE_PASSWORD_ENCODER_PLUGINS_FILE, java.nio.file.Path.of(
        Pipelines.class.getResource( "/helixvfs-password-encoders.xml" ).toURI() ).toString() );
      MetaStoreConst.enableDefaultToLocalXml();
      KettleEnvironment.init( false );
      ConnectionManager.getInstance().setMetastoreSupplier( MetaStoreConst.getDefaultMetastoreSupplier() );
      ConnectionManager.getInstance().addConnectionProvider( CloudStorageDetails.TYPE, new CloudStorageConnectionProvider() );
      HelixVfsLifecyclePlugin.mount( KettleVFS.getInstance().getFileSystemManager(), new PdiConnectionResolver() );
      // the plugin's run-end hooks, as Kettle finds them in the plugin's folder (a worker run's grant ends with it)
      org.pentaho.di.core.extension.ExtensionPointPluginType points =
        org.pentaho.di.core.extension.ExtensionPointPluginType.getInstance();
      points.registerCustom( org.pentaho.di.plugins.helixvfs.grant.RunGrants.OnTransFinish.class, "",
        "HelixVfsRunGrantTransFinish", "TransformationFinish", "Ends a worker run's grant", null );
      points.registerCustom( org.pentaho.di.plugins.helixvfs.grant.RunGrants.OnJobFinish.class, "",
        "HelixVfsRunGrantJobFinish", "JobFinish", "Ends a worker run's grant", null );
      org.pentaho.di.core.extension.ExtensionPointMap.getInstance().reInitialize();
      started = true;
    }
    return ConnectionManager.getInstance();
  }

  /** Turns PDI's AES password encoder on, with a key file of the test's. */
  static void aesOn() throws Exception {
    java.nio.file.Path key = java.nio.file.Files.createTempFile( "helixvfs-aes", ".key" );
    java.nio.file.Files.writeString( key, "helixvfs-test-key-0123456789abcd" ); // 32 bytes: AES-256
    System.setProperty( "KETTLE_AES_KEY_FILE", key.toString() );
    org.pentaho.di.core.encryption.Encr.init( "AES" );
  }

  /** Back to PDI's own password encoder, the default. */
  static void aesOff() throws Exception {
    org.pentaho.di.core.encryption.Encr.init( "Kettle" );
  }

  /** The saved file of connection {@code name} in the test's connection store. */
  static String savedFile( String name ) throws Exception {
    return java.nio.file.Files.readString( metastore.resolve( "metastore" ).resolve( "pentaho" )
      .resolve( "Cloud storage (VFS) connection" ).resolve( name + ".xml" ) );
  }

  /** Text file input, CSV (name, amount), from {@code in}, text file output (name, amount) to {@code out}. */
  static TransMeta copyCsv( String in, String out ) {
    TransMeta t = new TransMeta();
    t.setName( "copy csv" );

    // Text file input reads through PDI's file system manager (CSV input reads local files only)
    TextFileInputMeta in2 = new TextFileInputMeta();
    in2.setDefault();
    in2.allocate( 1, 2, 0 );
    in2.inputFiles.fileName[ 0 ] = in;
    in2.inputFiles.fileMask[ 0 ] = "";
    in2.inputFiles.excludeFileMask[ 0 ] = "";
    in2.inputFiles.fileRequired[ 0 ] = "Y";
    in2.inputFiles.includeSubFolders[ 0 ] = "N";
    in2.content.fileType = "CSV";
    in2.content.separator = ",";
    in2.content.enclosure = "\"";
    in2.content.header = true;
    in2.content.nrHeaderLines = 1;
    in2.content.fileFormat = "mixed";
    BaseFileField name = new BaseFileField( "name", -1, -1 );
    name.setType( ValueMetaInterface.TYPE_STRING );
    BaseFileField amount = new BaseFileField( "amount", -1, -1 );
    amount.setType( ValueMetaInterface.TYPE_INTEGER );
    amount.setFormat( "0" );
    in2.inputFields = new BaseFileField[] { name, amount };
    StepMeta read = new StepMeta( "TextFileInput", "read", in2 );
    t.addStep( read );

    TextFileOutputMeta txt = new TextFileOutputMeta();
    txt.setDefault();
    txt.setFileName( out );
    txt.setExtension( "" );
    txt.setSeparator( "," );
    txt.setEnclosure( "\"" );
    txt.setHeaderEnabled( true );
    TextFileField oName = new TextFileField();
    oName.setName( "name" );
    oName.setType( ValueMetaInterface.TYPE_STRING );
    TextFileField oAmount = new TextFileField();
    oAmount.setName( "amount" );
    oAmount.setType( ValueMetaInterface.TYPE_INTEGER );
    oAmount.setFormat( "0" );
    txt.setOutputFields( new TextFileField[] { oName, oAmount } );
    StepMeta write = new StepMeta( "TextFileOutput", "write", txt );
    t.addStep( write );
    t.addTransHop( new TransHopMeta( read, write ) );
    return t;
  }

  /** A finished run: whether it failed (a step failed to start or had errors) and its log. */
  static final class Run {
    final boolean failed;
    final String log;

    Run( boolean failed, String log ) {
      this.failed = failed;
      this.log = log;
    }
  }

  /** Runs it to the end; a step that can't start (its file can't be opened) is a failed run, as in Pan. */
  /** Variables every run gets, as a job's variables (such as those the Load Secrets job entry sets) reach its runs. */
  static final Map<String, String> RUN_VARIABLES = new java.util.concurrent.ConcurrentHashMap<>();

  /** {@link #RUN_VARIABLES} as a variable space, for the tests' own clients. */
  static org.pentaho.di.core.variables.VariableSpace runVariables() {
    org.pentaho.di.core.variables.Variables v = new org.pentaho.di.core.variables.Variables();
    v.initializeVariablesFrom( null );
    RUN_VARIABLES.forEach( v::setVariable );
    return v;
  }

  static Run run( TransMeta meta ) {
    // as a job hands its variables to a transformation it runs: to the transformation and its definition, whose
    // variables some steps use (Text file input lists its files with them)
    RUN_VARIABLES.forEach( meta::setVariable );
    Trans trans = new Trans( meta );
    RUN_VARIABLES.forEach( trans::setVariable );
    trans.setLogLevel( LogLevel.DETAILED );
    boolean failed = false;
    try {
      trans.execute( null );
      trans.waitUntilFinished();
    } catch ( org.pentaho.di.core.exception.KettleException e ) {
      failed = true;
    }
    failed |= trans.getErrors() > 0;
    return new Run( failed, KettleLogStore.getAppender().getBuffer( trans.getLogChannelId(), true ).toString() );
  }
}
