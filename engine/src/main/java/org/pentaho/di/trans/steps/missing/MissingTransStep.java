/*! ******************************************************************************
 *
 * Pentaho Data Integration
 *
 * Copyright (C) 2002-2017 by Hitachi Vantara : http://www.pentaho.com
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

package org.pentaho.di.trans.steps.missing;

import com.crosswalkdata.dataflow.steps.RemovedSteps;
import org.pentaho.di.i18n.BaseMessages;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepDataInterface;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.step.StepMetaInterface;
import org.pentaho.di.trans.steps.dummytrans.DummyTrans;

public class MissingTransStep extends DummyTrans {
  private static Class<?> PKG = MissingTransStep.class; // for i18n purposes, needed by Translator2!!

  public MissingTransStep( StepMeta stepMeta, StepDataInterface stepDataInterface, int copyNr, TransMeta transMeta,
      Trans trans ) {
    super( stepMeta, stepDataInterface, copyNr, transMeta, trans );
  }

  public boolean init( StepMetaInterface smi, StepDataInterface sdi ) {
    if ( super.init( smi, sdi ) ) {
      logError( cannotRunMessage( getStepname(), smi ) );
    }
    return false;
  }

  /** Names the step and its unavailable type, and says when this build removed that step type. */
  static String cannotRunMessage( String stepName, StepMetaInterface smi ) {
    String typeId = smi instanceof MissingTrans ? ( (MissingTrans) smi ).getMissingPluginId() : null;
    if ( typeId == null ) {
      return BaseMessages.getString( PKG, "MissingTransStep.Log.CannotRunTrans" );
    }
    String removed = RemovedSteps.removedStepName( typeId );
    if ( removed != null ) {
      return BaseMessages.getString( PKG, "MissingTransStep.Log.StepTypeRemoved", stepName, typeId, removed );
    }
    return BaseMessages.getString( PKG, "MissingTransStep.Log.StepTypeNotAvailable", stepName, typeId );
  }

}
