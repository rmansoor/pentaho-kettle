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

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

import org.pentaho.di.core.encryption.Encr;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.KettleLoggingEvent;
import org.pentaho.di.core.logging.LogMessage;
import org.pentaho.di.core.logging.LogMessageInterface;

/**
 * The texts that must not appear in Kettle's log while a server run uses them: its passwords and its token. Every line of
 * Kettle's log goes through here before it is stored, so Carte's log pages, log files Kettle writes and what Tray gets are
 * covered. What drivers and libraries write by themselves, to Java's log, log4j or the console, is masked by
 * {@link OutputMasks} with the same texts.
 */
final class RunMasks {

  static final String MASK = "***";
  private static final Map<String, List<String>> BY_RUN = new ConcurrentHashMap<>();
  private static volatile List<String> all = List.of();
  /** Instead of a line that couldn't be checked. */
  static final String LEFT_OUT = "(this line was left out: it couldn't be checked for passwords)";
  private static final UnaryOperator<KettleLoggingEvent> FILTER = RunMasks::filter;

  private RunMasks() {
  }

  /**
   * Starts looking at this Carte's log lines.
   *
   * @throws LinkageError on a Kettle whose log can't be filtered
   */
  static void install() {
    KettleLogStore.getAppender().setFilter( FILTER );
  }

  /** False when something else on this Carte has set its own filter since: then nothing is masked any more. */
  static boolean isInstalled() {
    return KettleLogStore.getAppender().getFilter() == FILTER;
  }

  static void add( String run, Collection<String> texts ) {
    Set<String> forms = new LinkedHashSet<>();
    for ( String t : texts == null ? List.<String>of() : texts ) {
      if ( t != null && !t.isBlank() ) {
        forms.add( t );
        // The same secret as it looks in an address, in XML and in Kettle's own files.
        forms.add( URLEncoder.encode( t, StandardCharsets.UTF_8 ) );
        forms.add( t.replace( "&", "&amp;" ).replace( "<", "&lt;" ).replace( ">", "&gt;" ) );
        forms.add( Encr.encryptPassword( t ) );
      }
    }
    BY_RUN.put( run, List.copyOf( forms ) );
    refresh();
    // Something may have replaced a hook since the last run: a new log4j configuration, a new handler, another console.
    OutputMasks.refresh();
  }

  static void remove( String run ) {
    // What the console still holds back goes out while this run's texts are still known.
    try {
      OutputMasks.flushPending();
    } catch ( RuntimeException | LinkageError e ) {
      // its lines are written masked by whatever run is still going, or not at all
    }
    BY_RUN.remove( run );
    refresh();
  }

  /** For tests: forgets every run's texts now, without waiting for their runs' time after the end. */
  static void clear() {
    BY_RUN.clear();
    refresh();
  }

  /** No run is going: there is nothing to hide. */
  static boolean none() {
    return all.isEmpty();
  }

  private static synchronized void refresh() {
    // The longest first, or a password that starts with another one would show its end.
    all = BY_RUN.values().stream().flatMap( List::stream ).distinct()
      .sorted( Comparator.comparingInt( String::length ).reversed() ).toList();
  }

  static String mask( String text ) {
    String out = text;
    if ( out != null ) {
      for ( String secret : all ) {
        out = out.replace( secret, MASK );
      }
    }
    return out;
  }

  /** Never throws, because it runs inside whatever is logging, and never lets a line through that it couldn't check. */
  static KettleLoggingEvent filter( KettleLoggingEvent event ) {
    if ( all.isEmpty() || event.getMessage() == null ) {
      return event;
    }
    try {
      return masked( event );
    } catch ( Exception | LinkageError | StackOverflowError e ) {
      event.setMessage( leftOut( event ) );
      return event;
    }
  }

  private static LogMessage leftOut( KettleLoggingEvent event ) {
    try {
      // With its channel, so it shows in the run's log.
      return new LogMessage( LEFT_OUT, ( (LogMessageInterface) event.getMessage() ).getLogChannelId(), event.getLevel() );
    } catch ( Exception | LinkageError | StackOverflowError e ) {
      return new LogMessage( LEFT_OUT, event.getLevel() );
    }
  }

  private static KettleLoggingEvent masked( KettleLoggingEvent event ) {
    if ( event.getMessage() instanceof LogMessageInterface m ) {
      String text = m.getMessage();
      String masked = mask( text );
      if ( masked != null && !masked.equals( text ) ) {
        // The text is complete now; a brace in it isn't a place for an argument any more.
        event.setMessage( new LogMessage( masked, m.getLogChannelId(), m.getLevel() ) );
      }
    } else {
      event.setMessage( mask( event.getMessage().toString() ) );
    }
    return event;
  }
}
