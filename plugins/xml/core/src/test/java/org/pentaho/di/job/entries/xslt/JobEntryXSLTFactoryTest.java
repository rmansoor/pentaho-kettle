// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package org.pentaho.di.job.entries.xslt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import javax.xml.transform.TransformerFactory;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.Result;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.job.Job;
import org.pentaho.di.job.JobMeta;

/** CWDI-614: the XSLT job entry with the JAXP default and with Saxon-HE (XSLT 1.0 and 2.0). */
public class JobEntryXSLTFactoryTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private static final String XML = "<?xml version=\"1.0\"?><people><p>ann</p><p>bob</p><p>cy</p></people>";

  /** XSLT 1.0: both factories can run it. */
  private static final String XSL_1 = "<?xml version=\"1.0\"?>"
    + "<xsl:stylesheet version=\"1.0\" xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\">"
    + "<xsl:output method=\"text\"/>"
    + "<xsl:template match=\"/\"><xsl:value-of select=\"count(/people/p)\"/></xsl:template>"
    + "</xsl:stylesheet>";

  /** XSLT 2.0: a sequence expression and string-join, which the JDK's XSLT 1.0 processor doesn't have. */
  private static final String XSL_2 = "<?xml version=\"1.0\"?>"
    + "<xsl:stylesheet version=\"2.0\" xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\">"
    + "<xsl:output method=\"text\"/>"
    + "<xsl:template match=\"/\">"
    + "<xsl:value-of select=\"string-join(for $n in /people/p return upper-case($n), ',')\"/>"
    + "</xsl:template></xsl:stylesheet>";

  @BeforeClass
  public static void initKettle() throws KettleException {
    KettleEnvironment.init( false );
  }

  private String run( String factory, String xsl ) throws Exception {
    File xml = tmp.newFile( "in.xml" );
    File sheet = tmp.newFile( "sheet.xsl" );
    File out = new File( tmp.getRoot(), "out.txt" );
    Files.write( xml.toPath(), XML.getBytes( StandardCharsets.UTF_8 ) );
    Files.write( sheet.toPath(), xsl.getBytes( StandardCharsets.UTF_8 ) );

    JobEntryXSLT entry = new JobEntryXSLT( "xslt" );
    entry.setParentJob( new Job( null, new JobMeta() ) );
    entry.setxmlFilename( xml.getAbsolutePath() );
    entry.setxslFilename( sheet.getAbsolutePath() );
    entry.setoutputFilename( out.getAbsolutePath() );
    entry.setXSLTFactory( factory );

    Result result = entry.execute( new Result(), 0 );
    assertTrue( factory + " run failed", result.getResult() );
    assertEquals( 0, result.getNrErrors() );
    return new String( Files.readAllBytes( out.toPath() ), StandardCharsets.UTF_8 ).trim();
  }

  @Test
  public void jaxpRunsXslt1() throws Exception {
    assertEquals( "3", run( JobEntryXSLT.FACTORY_JAXP, XSL_1 ) );
  }

  @Test
  public void saxonRunsXslt1() throws Exception {
    assertEquals( "3", run( JobEntryXSLT.FACTORY_SAXON, XSL_1 ) );
  }

  @Test
  public void saxonRunsXslt2() throws Exception {
    assertEquals( "ANN,BOB,CY", run( JobEntryXSLT.FACTORY_SAXON, XSL_2 ) );
  }

  @Test
  public void saxonFactoryIsSaxonHe() {
    TransformerFactory factory = new net.sf.saxon.TransformerFactoryImpl();
    String edition = new net.sf.saxon.Configuration().getEditionCode();
    assertEquals( "HE", edition );
    assertTrue( factory.getClass().getName().startsWith( "net.sf.saxon." ) );
  }
}
