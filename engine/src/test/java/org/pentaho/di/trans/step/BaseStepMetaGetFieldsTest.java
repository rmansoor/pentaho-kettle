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

package org.pentaho.di.trans.step;

import org.junit.Test;
import org.pentaho.di.core.bowl.Bowl;
import org.pentaho.di.core.bowl.DefaultBowl;
import org.pentaho.di.core.exception.KettleStepException;
import org.pentaho.di.core.row.RowMeta;
import org.pentaho.di.core.row.RowMetaInterface;
import org.pentaho.di.core.row.value.ValueMetaString;
import org.pentaho.di.core.variables.VariableSpace;
import org.pentaho.di.core.variables.Variables;
import org.pentaho.di.repository.Repository;
import org.pentaho.metastore.api.IMetaStore;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;

/**
 * CWDI-399: transformations ask a step for its fields through getFields(Bowl, ...). A step written for Kettle before
 * 11.1 overrides only an older variant; BaseStepMeta forwards the Bowl variants to it.
 */
public class BaseStepMetaGetFieldsTest {

  /** Overrides only the older 7-argument variant, as most plugin steps do. */
  public static class Old7 extends BaseStepMeta {
    @Override
    public void getFields( RowMetaInterface row, String name, RowMetaInterface[] info, StepMeta nextStep,
                           VariableSpace space, Repository repository, IMetaStore metaStore ) {
      row.addValueMeta( new ValueMetaString( "old7" ) );
    }
  }

  /** Overrides only the older 5-argument variant. */
  public static class Old5 extends BaseStepMeta {
    @Override
    public void getFields( RowMetaInterface row, String name, RowMetaInterface[] info, StepMeta nextStep,
                           VariableSpace space ) {
      row.addValueMeta( new ValueMetaString( "old5" ) );
    }
  }

  /** Overrides only the Bowl variant, as Kettle 11.1's own steps do: it must work as before. */
  public static class Bowl8 extends BaseStepMeta {
    @Override
    public void getFields( Bowl bowl, RowMetaInterface row, String name, RowMetaInterface[] info, StepMeta nextStep,
                           VariableSpace space, Repository repository, IMetaStore metaStore ) {
      row.addValueMeta( new ValueMetaString( "bowl8" ) );
    }
  }

  /** Overrides both: the Bowl variant wins and the older one isn't called as well. */
  public static class Both extends Bowl8 {
    @Override
    public void getFields( RowMetaInterface row, String name, RowMetaInterface[] info, StepMeta nextStep,
                           VariableSpace space, Repository repository, IMetaStore metaStore ) {
      row.addValueMeta( new ValueMetaString( "old7" ) );
    }
  }

  /** An older override that calls super first: no loop, and its own field once. */
  public static class Old7CallsSuper extends BaseStepMeta {
    @Override
    public void getFields( RowMetaInterface row, String name, RowMetaInterface[] info, StepMeta nextStep,
                           VariableSpace space, Repository repository, IMetaStore metaStore )
      throws KettleStepException {
      super.getFields( row, name, info, nextStep, space, repository, metaStore );
      row.addValueMeta( new ValueMetaString( "old7" ) );
    }
  }

  /** Overrides nothing: rows pass through unchanged. */
  public static class None extends BaseStepMeta {
  }

  private static RowMetaInterface input() {
    RowMeta row = new RowMeta();
    row.addValueMeta( new ValueMetaString( "in" ) );
    return row;
  }

  /** The way TransMeta asks (the 8-argument Bowl variant). */
  private static java.util.List<String> askedWithBowl( BaseStepMeta meta ) throws KettleStepException {
    RowMetaInterface row = input();
    meta.getFields( DefaultBowl.getInstance(), row, "step", null, null, new Variables(), null, null );
    return Arrays.asList( row.getFieldNames() );
  }

  /** The 6-argument Bowl variant. */
  private static java.util.List<String> askedWithBowl6( BaseStepMeta meta ) throws KettleStepException {
    RowMetaInterface row = input();
    meta.getFields( DefaultBowl.getInstance(), row, "step", null, null, new Variables() );
    return Arrays.asList( row.getFieldNames() );
  }

  @Test
  public void aStepOverridingOnlyTheOlderVariantDeclaresItsFields() throws Exception {
    assertEquals( Arrays.asList( "in", "old7" ), askedWithBowl( new Old7() ) );
  }

  @Test
  public void aStepOverridingOnlyTheOldest5ArgumentVariantDeclaresItsFields() throws Exception {
    assertEquals( Arrays.asList( "in", "old5" ), askedWithBowl( new Old5() ) );
    assertEquals( Arrays.asList( "in", "old5" ), askedWithBowl6( new Old5() ) );
  }

  @Test
  public void aStepOverridingTheBowlVariantStillWorks() throws Exception {
    assertEquals( Arrays.asList( "in", "bowl8" ), askedWithBowl( new Bowl8() ) );
    RowMetaInterface row = input();
    new Bowl8().getFields( row, "step", null, null, new Variables(), null, null );
    assertEquals( Arrays.asList( "in", "bowl8" ), Arrays.asList( row.getFieldNames() ) );
  }

  @Test
  public void aStepOverridingBothIsAskedOnlyThroughTheBowlVariant() throws Exception {
    assertEquals( Arrays.asList( "in", "bowl8" ), askedWithBowl( new Both() ) );
  }

  @Test
  public void anOlderOverrideCallingSuperDoesNotLoop() throws Exception {
    assertEquals( Arrays.asList( "in", "old7" ), askedWithBowl( new Old7CallsSuper() ) );
    // and the older variant, asked directly, still gives the same
    RowMetaInterface row = input();
    new Old7CallsSuper().getFields( row, "step", null, null, new Variables(), null, null );
    assertEquals( Arrays.asList( "in", "old7" ), Arrays.asList( row.getFieldNames() ) );
    // the guard is cleared afterwards: the next step asked on this thread forwards again
    assertEquals( Arrays.asList( "in", "old7" ), askedWithBowl( new Old7() ) );
  }

  @Test
  public void aStepOverridingNothingPassesRowsThrough() throws Exception {
    assertEquals( Collections.singletonList( "in" ), askedWithBowl( new None() ) );
    assertEquals( Collections.singletonList( "in" ), askedWithBowl6( new None() ) );
  }
}
