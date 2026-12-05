// Original implementations by Jürgen Moßgraber - mossgrabers.de
// Gemma 4 12b - Gemini 3.x flash vibe coded following Jürgen Moßgraber work as a guideline
// (c) 2021-2026
// Licensed under LGPLv3 - http://www.gnu.org/licenses/lgpl-3.0.txt

package de.mossgrabers.projectconverter.format.ableton;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import de.mossgrabers.projectconverter.INotifier;
import de.mossgrabers.projectconverter.core.AbstractCoreTask;
import de.mossgrabers.projectconverter.core.DawProjectContainer;
import de.mossgrabers.projectconverter.core.ISourceFormat;
import de.mossgrabers.projectconverter.core.TimeUtils;
import de.mossgrabers.projectconverter.vst.Vst3Preset;
import de.mossgrabers.tools.ui.BasicConfig;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser.ExtensionFilter;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.xml.sax.SAXException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import com.bitwig.dawproject.Project;
import com.bitwig.dawproject.Track;
import com.bitwig.dawproject.Channel;
import com.bitwig.dawproject.MixerRole;
import com.bitwig.dawproject.ContentType;
import com.bitwig.dawproject.Arrangement;
import com.bitwig.dawproject.FileReference;
import com.bitwig.dawproject.Interpolation;
import com.bitwig.dawproject.BoolParameter;
import com.bitwig.dawproject.Unit;
import com.bitwig.dawproject.device.DeviceRole;
import com.bitwig.dawproject.device.Vst3Plugin;
import com.bitwig.dawproject.timeline.Lanes;
import com.bitwig.dawproject.timeline.Clips;
import com.bitwig.dawproject.timeline.Clip;
import com.bitwig.dawproject.timeline.Audio;
import com.bitwig.dawproject.timeline.Notes;
import com.bitwig.dawproject.timeline.Note;
import com.bitwig.dawproject.timeline.TimeUnit;
import com.bitwig.dawproject.TimeSignatureParameter;
import com.bitwig.dawproject.RealParameter;
import com.bitwig.dawproject.Application;
import com.bitwig.dawproject.Transport;
import com.bitwig.dawproject.timeline.Points;
import com.bitwig.dawproject.timeline.Markers;


import com.bitwig.dawproject.timeline.AutomationTarget;
import com.bitwig.dawproject.timeline.RealPoint;
import com.bitwig.dawproject.Send; 
import com.bitwig.dawproject.SendType;
import com.bitwig.dawproject.Referenceable;

/**
 * Detector for Ableton Live projects (.als).
 *
 * Uses abletoolz to extract the XML representation and then parses it.
 *
 * @author Jurgen Mossgraber
 */
public class AbletonDetector extends AbstractCoreTask implements ISourceFormat
{
    private static final ExtensionFilter EXTENSION_FILTER = new ExtensionFilter ("Ableton Live", "*.als");

    public AbletonDetector (final INotifier notifier)
    {
        super ("Ableton", notifier);
    }

    @Override
    public Node getEditPane ()
    {
        final VBox panel = new VBox (10);
        panel.getChildren ().add (new Label ("Reads Ableton Live projects (.als) using abletoolz."));
        return panel;
    }

    @Override
    public void saveSettings (final BasicConfig config)
    {
        // No settings
    }

    @Override
    public void loadSettings (final BasicConfig config)
    {
        // No settings
    }

    @Override
    public void shutdown ()
    {
        // Nothing to clean up
    }

    @Override
    public void cancel ()
    {
        // Nothing to cancel
    }

    @Override
    public ExtensionFilter getExtensionFilter ()
    {
        return EXTENSION_FILTER;
    }

    @Override
    public DawProjectContainer read (final File sourceFile) throws IOException, ParseException
    {
        System.out.println ("[DEBUG-FLOW] Inizio lettura nativa file .als: " + sourceFile.getAbsolutePath ());

        final Document doc;
        Referenceable.setAutoID (true);
        try (final InputStream fileIn = new BufferedInputStream (new FileInputStream (sourceFile)))
        {
            fileIn.mark (4);
            final int byte1 = fileIn.read ();
            final int byte2 = fileIn.read ();
            fileIn.reset ();

            final InputStream xmlStream;
            // GZIP Magic Bytes: 0x1F, 0x8B
            if (byte1 == 0x1f && byte2 == 0x8b)
            {
                System.out.println ("[DEBUG-FLOW] Rilevato archivio GZIP valido, decompressione in memoria...");
                xmlStream = new GZIPInputStream (fileIn);
            }
            else
            {
                System.out.println ("[DEBUG-FLOW] File non compresso in GZIP, parsing come XML plain text...");
                xmlStream = fileIn;
            }

            final DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance ();
            factory.setFeature ("http://apache.org/xml/features/disallow-doctype-decl", false);
            final DocumentBuilder builder = factory.newDocumentBuilder ();
            doc = builder.parse (xmlStream);
        }
        catch (final ParserConfigurationException | SAXException e)
        {
            throw new IOException ("Errore durante il parsing del contenuto XML di Ableton: " + e.getMessage (), e);
        }

        System.out.println ("[DEBUG-FLOW] XML Ableton caricato ed elaborato con successo.");
        try
        {
            return parseAbletonXml (doc, sourceFile);
        }
        catch (final Throwable t)
        {
            System.err.println ("[DEBUG-STACKTRACE] Errore durante parseAbletonXml per: " + sourceFile.getAbsolutePath ());
            t.printStackTrace ();
            throw t;
        }
    }

    private String getNameWithoutExtension (final File file)
    {
        String name = file.getName ();
        if (name.endsWith (".als"))
            name = name.substring (0, name.length () - 4);
        return name;
    }

    private static final class VstParamMapping
    {
        private final RealParameter parameter;
        private final double min;
        private final double max;

        private VstParamMapping (final RealParameter parameter, final double min, final double max)
        {
            this.parameter = parameter;
            this.min = min;
            this.max = max;
        }
    }

    private static final double MIN_SEND_GAIN_THRESHOLD = 1e-4;
    private static final double MAX_SEND_GAIN_LINEAR    = 1.0; // 0 dB unity gain

    private static double clampSendGainLinear (final double gain)
    {
        if (!Double.isFinite (gain))
            return 0.0;
        return Math.max (0.0, Math.min (MAX_SEND_GAIN_LINEAR, gain));
    }

    /**
     * Identifies one sidechain signal on a destination track: the same source with the same tap
     * (pre/post) and the same gain can be shared by several plugins, otherwise a separate stereo
     * pair is needed.
     */
    private record SidechainKey (Channel source, SendType type, long gainMilli)
    {
    }

    private static final class PendingSidechainLink
    {
        private final String targetValue;
        private final String upperDisplayString;
        private final String lowerDisplayString;
        private final double gainLinear;
        private final Channel destChannel;
        private final String destTrackName;
        private final String pluginName;
        private final Vst3Plugin targetPlugin;

        private PendingSidechainLink (final String targetValue,
                                      final String upperDisplayString,
                                      final String lowerDisplayString,
                                      final double gainLinear,
                                      final Channel destChannel,
                                      final String destTrackName,
                                      final String pluginName,
                                      final Vst3Plugin targetPlugin)
        {
            this.targetValue = targetValue;
            this.upperDisplayString = upperDisplayString;
            this.lowerDisplayString = lowerDisplayString;
            this.gainLinear = gainLinear;
            this.destChannel = destChannel;
            this.destTrackName = destTrackName;
            this.pluginName = pluginName;
            this.targetPlugin = targetPlugin;
        }
    }

    private DawProjectContainer parseAbletonXml (final Document doc, final File sourceFile) throws IOException
    {
        final Element root = doc.getDocumentElement ();

        // 1. Ricerca del BPM globale
        double tempo = 120.0;
        final NodeList tempoNodes = root.getElementsByTagName ("Tempo");
        for (int i = 0; i < tempoNodes.getLength (); i++)
        {
            Element tempoElem = (Element) tempoNodes.item (i);
            Element manualElem = (Element) tempoElem.getElementsByTagName ("Manual").item (0);
            if (manualElem != null && manualElem.hasAttribute ("Value"))
            {
                double val = Double.parseDouble (manualElem.getAttribute ("Value"));
                if (val >= 20.0 && val <= 999.0)
                {
                    tempo = val;
                    break;
                }
            }
        }
        System.out.println ("[DEBUG-FLOW] BPM Rilevato: " + tempo);

        final DawProjectContainer container = new DawProjectContainer (getNameWithoutExtension (sourceFile), new AbletonMediaFiles (sourceFile));
        final Project project = container.getProject ();
        final AbletonMediaFiles mediaFiles = (AbletonMediaFiles) container.getMediaFiles ();

        project.application = new Application ();
        project.application.name = "Ableton Live";
        project.application.version = "1.0";

        project.transport = new Transport ();
        project.transport.tempo = new RealParameter ();
        project.transport.tempo.value = Double.valueOf (tempo);

        project.transport.timeSignature = new TimeSignatureParameter ();
        project.transport.timeSignature.numerator = Integer.valueOf (4);
        project.transport.timeSignature.denominator = Integer.valueOf (4);

        project.arrangement = new Arrangement ();
        project.arrangement.lanes = new Lanes ();
        TimeUtils.setTimeUnit (project.arrangement.lanes, false);

        project.arrangement.timeSignatureAutomation = new Points ();
        project.arrangement.tempoAutomation = null;
        project.arrangement.markers = new Markers ();

        // Raccolta ReturnTrack in ordine di apparizione e automazioni per PointeeId
        final List<Channel> returnChannels = parseReturnTracks (root, project, mediaFiles, container, tempo, sourceFile);
        final Map<String, Points> envelopesByPointeeId = collectAutomationEnvelopesByPointeeId (root);

        // 2. Recupero nodi traccia effettivi
        final List<Element> trackElements = new ArrayList<> ();
        final NodeList tracksList = root.getElementsByTagName ("Tracks");
        if (tracksList.getLength () > 0)
        {
            Element tracksElem = (Element) tracksList.item (0);
            org.w3c.dom.Node child = tracksElem.getFirstChild ();
            while (child != null)
            {
                if (child.getNodeType () == org.w3c.dom.Node.ELEMENT_NODE)
                {
                    String nodeName = child.getNodeName ();
                    if ("AudioTrack".equals (nodeName) || "MidiTrack".equals (nodeName) || "GroupTrack".equals (nodeName))
                    {
                        trackElements.add ((Element) child);
                    }
                }
                child = child.getNextSibling ();
            }
        }

        System.out.println ("[DEBUG-FLOW] Tracce totali (incluse GroupTrack): " + trackElements.size ());

        // Mappe per la gerarchia Parent-Child e lookup Sidechain
        final Map<String, Track> idToTrackMap = new HashMap<> ();
        final Map<String, Lanes> idToLaneMap = new HashMap<> ();
        final Map<Track, String> trackToParentIdMap = new HashMap<> ();
        final Map<String, Channel> idToChannelMap = new HashMap<> ();
        final Map<String, Channel> nameToChannelMap = new HashMap<> ();
        final List<PendingSidechainLink> pendingSidechains = new ArrayList<> ();
        final List<Track> orderedTracks = new ArrayList<> ();

        int trackIndex = 0;
        for (final Element trackElem : trackElements)
        {
            trackIndex++;
            final String nodeName = trackElem.getNodeName ();
            final boolean isMidi = "MidiTrack".equals (nodeName);
            final boolean isGroup = "GroupTrack".equals (nodeName);

            final String trackId = trackElem.hasAttribute ("Id") ? trackElem.getAttribute ("Id") : String.valueOf (trackIndex);

            final Track track = new Track ();
            if (isGroup)
            {
                // In DAWproject/Reaper, una summing folder ha contentType = TRACKS
                track.contentType = new ContentType[] { ContentType.TRACKS };
                track.tracks = new ArrayList<> ();
            }
            else
            {
                track.contentType = isMidi ? new ContentType[] { ContentType.NOTES } : new ContentType[] { ContentType.AUDIO };
            }

            // Nome della traccia
            String defaultPrefix = isGroup ? "Group " : (isMidi ? "MIDI " : "Audio ");
            String trackName = defaultPrefix + trackIndex;
            final NodeList nameList = trackElem.getElementsByTagName ("Name");
            if (nameList.getLength () > 0)
            {
                Element nameElem = (Element) nameList.item (0);
                Element effName = (Element) nameElem.getElementsByTagName ("EffectiveName").item (0);
                if (effName != null && effName.hasAttribute ("Value") && !effName.getAttribute ("Value").isBlank ())
                    trackName = effName.getAttribute ("Value");
            }
            track.name = trackName;

            // Creazione della Lane di Arrangiamento
            final Lanes trackLane = new Lanes ();
            trackLane.track = track;
            trackLane.timeUnit = TimeUnit.BEATS;
            trackLane.lanes = new ArrayList<> ();

            final Clips trackClips = new Clips ();
            trackClips.timeUnit = TimeUnit.BEATS;
            trackLane.lanes.add (trackClips);

            // Creazione Channel e Mixer + raccolta target ID per automazioni Volume/Pan e Sends
            track.channel = new Channel ();
            track.channel.name = trackName;
            track.channel.role = isGroup ? MixerRole.MASTER : MixerRole.REGULAR;
            track.channel.audioChannels = Integer.valueOf (2);
            track.channel.devices = new ArrayList<> ();
            track.channel.sends = new ArrayList<> ();

            idToChannelMap.put (trackId, track.channel);
            nameToChannelMap.putIfAbsent (trackName, track.channel);

            final Map<String, RealParameter> targetIdToParam = new HashMap<> ();
            parseTrackMixer (trackElem, track.channel, trackLane, trackName, targetIdToParam, returnChannels, envelopesByPointeeId);

            // Parsing Plugins / VST3 + raccolta mapping parametri VST3 + SideChain pendenti
            final Map<String, VstParamMapping> vstParamMappings = new HashMap<> ();
            parseTrackDevices (trackElem, track, trackIndex, mediaFiles, vstParamMappings, pendingSidechains);

            if (isMidi)
            {
                parseMidiClips (trackElem, trackClips, trackName);
            }
            else if (!isGroup)
            {
                parseAudioClips (trackElem, trackClips, trackName, tempo, sourceFile, mediaFiles, container);
            }

            // Parsing Automazioni Volume / Pan e parametri VST3 di traccia
            parseTrackEnvelopes (trackElem, trackLane, track.channel, targetIdToParam, vstParamMappings, trackName);

            // Mappatura Id e ParentGroupId
            idToTrackMap.put (trackId, track);
            idToLaneMap.put (trackId, trackLane);
            orderedTracks.add (track);

            String parentGroupId = "-1";
            final NodeList groupNodes = trackElem.getElementsByTagName ("TrackGroupId");
            if (groupNodes.getLength () > 0)
            {
                Element grpElem = (Element) groupNodes.item (0);
                if (grpElem.hasAttribute ("Value"))
                    parentGroupId = grpElem.getAttribute ("Value");
            }
            trackToParentIdMap.put (track, parentGroupId);
        }

        // Assemblaggio della Gerarchia Summing Folders (Parent-Child)
        for (final Track track : orderedTracks)
        {
            final String parentId = trackToParentIdMap.get (track);
            final Lanes trackLane = idToLaneMap.get (getTrackIdByTrack (idToTrackMap, track));

            if (parentId != null && !"-1".equals (parentId) && idToTrackMap.containsKey (parentId))
            {
                final Track parentGroup = idToTrackMap.get (parentId);
                final Lanes parentLane = idToLaneMap.get (parentId);

                parentGroup.tracks.add (track);
                parentLane.lanes.add (trackLane);
                System.out.println ("[DEBUG-FLOW] Traccia '" + track.name + "' inserita nel Gruppo '" + parentGroup.name + "'");
            }
            else
            {
                // Traccia root di livello superiore
                project.structure.add (track);
                project.arrangement.lanes.lanes.add (trackLane);
            }
        }

        // 3. Recupero plugin / VST3 e automazioni di tempo dalla MainTrack (Master)
        final NodeList mainTrackNodes = root.getElementsByTagName ("MainTrack");
        final Element mainTrackElem = mainTrackNodes.getLength () > 0 ? (Element) mainTrackNodes.item (0) : null;
        if (mainTrackElem != null)
        {
            final Track masterTrack = new Track ();
            masterTrack.name = "Master";
            masterTrack.contentType = new ContentType[] { ContentType.AUDIO };
            masterTrack.channel = new Channel ();
            masterTrack.channel.name = "Master";
            masterTrack.channel.role = MixerRole.MASTER;
            masterTrack.channel.audioChannels = Integer.valueOf (2);
            masterTrack.channel.devices = new ArrayList<> ();

            parseTrackMixer (mainTrackElem, masterTrack.channel, null, "Master", null, Collections.emptyList (), null);
            parseTrackDevices (mainTrackElem, masterTrack, 0, mediaFiles, null, pendingSidechains);

            if (!masterTrack.channel.devices.isEmpty ())
            {
                project.structure.add (masterTrack);
                System.out.println ("[DEBUG-FLOW] Master track aggiunta con " + masterTrack.channel.devices.size () + " plugin VST3.");
            }
        }

        // Risoluzione multi-sidechain per traccia di destinazione: coppie 3/4 (idx 2), 5/6 (idx 4), 7/8 (idx 6)...
        final Map<Channel, Map<SidechainKey, Integer>> destToSourceAuxIndex = new HashMap<> ();
        final Map<Channel, Integer> destNextPairIndex = new HashMap<> ();

        for (final PendingSidechainLink link : pendingSidechains)
        {
            final Channel sourceChannel = resolveSidechainSourceChannel (link.targetValue, link.upperDisplayString, idToChannelMap, nameToChannelMap);
            System.out.println ("[DEBUG-SIDECHAIN-CHK] dest=" + link.destTrackName
                    + " plugin=" + link.pluginName
                    + " target=" + link.targetValue
                    + " upper=" + link.upperDisplayString
                    + " sourceChannel=" + (sourceChannel != null ? sourceChannel.name : "NULL"));

            if (sourceChannel != null && sourceChannel != link.destChannel)
            {
                SendType sendType = SendType.POST;
                final String lower = link.lowerDisplayString != null ? link.lowerDisplayString.toLowerCase () : "";
                final String target = link.targetValue != null ? link.targetValue.toLowerCase () : "";
                if (lower.contains ("pre") || target.contains ("prefx") || target.contains ("pre-fx"))
                    sendType = SendType.PRE;

                // Plugins using the same source with the same tap and gain share one pair, if they
                // differ (e.g. pre and post FX or different gain) each gets its own pair
                final SidechainKey key = new SidechainKey (sourceChannel, sendType, Math.round (link.gainLinear * 1000.0));
                final Map<SidechainKey, Integer> sourceMap = destToSourceAuxIndex.computeIfAbsent (link.destChannel, _ -> new HashMap<> ());
                final Integer auxChannelIdx;
                boolean isNewPair = false;
                if (sourceMap.containsKey (key))
                {
                    auxChannelIdx = sourceMap.get (key);
                }
                else
                {
                    final int pairOrder = destNextPairIndex.getOrDefault (link.destChannel, Integer.valueOf (0)).intValue ();
                    auxChannelIdx = Integer.valueOf (2 + pairOrder * 2); // 2 -> 3/4, 4 -> 5/6, 6 -> 7/8
                    sourceMap.put (key, auxChannelIdx);
                    destNextPairIndex.put (link.destChannel, Integer.valueOf (pairOrder + 1));
                    isNewPair = true;
                }

                // Tell the destination format on which channels the plugin expects the sidechain
                if (link.targetPlugin != null)
                    container.getRoutingHints ().setSidechainChannel (link.targetPlugin, auxChannelIdx.intValue ());

                // Same signal already routed to this destination pair: do not duplicate the send
                if (!isNewPair)
                    continue;

                if (sourceChannel.sends == null)
                    sourceChannel.sends = new ArrayList<> ();

                final Send scSend = new Send ();
                scSend.destination = link.destChannel;
                scSend.type = sendType;
                scSend.enable = new BoolParameter ();
                scSend.enable.value = Boolean.TRUE;
                scSend.volume = new RealParameter ();
                scSend.volume.unit = Unit.LINEAR;
                scSend.volume.min = Double.valueOf (0.0);
                scSend.volume.max = Double.valueOf (MAX_SEND_GAIN_LINEAR);
                scSend.volume.value = Double.valueOf (toReaperSendVolumeParamValue (link.gainLinear));

                sourceChannel.sends.add (scSend);
                container.getRoutingHints ().setSendDestinationChannel (scSend, auxChannelIdx.intValue ());

                final int totalPairs = destNextPairIndex.getOrDefault (link.destChannel, Integer.valueOf (1)).intValue ();
                final int requiredChannels = 2 + totalPairs * 2;
                if (link.destChannel.audioChannels == null || link.destChannel.audioChannels.intValue () < requiredChannels)
                    link.destChannel.audioChannels = Integer.valueOf (requiredChannels);

                System.out.println ("[DEBUG-SIDECHAIN] '" + sourceChannel.name + "' -> '" + link.destTrackName
                        + "' su plugin '" + link.pluginName + "' auxStartIdx=" + auxChannelIdx
                        + " (canali " + (auxChannelIdx.intValue () + 1) + "/" + (auxChannelIdx.intValue () + 2) + ")"
                        + ", nchan=" + link.destChannel.audioChannels + ", gain=" + link.gainLinear);
            }
        }

        parseTempoAutomation (root, mainTrackElem, project);
        if (project.arrangement != null && project.arrangement.tempoAutomation != null && !project.arrangement.tempoAutomation.points.isEmpty ())
        {
            final double baseTempo = (project.transport != null && project.transport.tempo != null && project.transport.tempo.value != null)
                    ? project.transport.tempo.value.doubleValue ()
                    : tempo;
            convertVst3EnvelopesToSeconds (project.arrangement.lanes, baseTempo, project.arrangement.tempoAutomation);
        }

        System.out.println ("[DEBUG-CHECK] Lanes arrangiamento: " + (project.arrangement != null && project.arrangement.lanes != null ? project.arrangement.lanes.lanes.size () : -1));
        return container;
    }

    private static String getTrackIdByTrack (final Map<String, Track> map, final Track target)
    {
        for (Map.Entry<String, Track> entry : map.entrySet ())
        {
            if (entry.getValue () == target)
                return entry.getKey ();
        }
        return "";
    }

    private void parseTrackMixer (final Element trackElem,
                                  final Channel channel,
                                  final Lanes trackLane,
                                  final String trackName,
                                  final Map<String, RealParameter> targetIdToParam,
                                  final List<Channel> returnChannels,
                                  final Map<String, Points> envelopesByPointeeId)
    {
        final NodeList mixerList = trackElem.getElementsByTagName ("Mixer");
        if (mixerList.getLength () == 0)
            return;

        final Element mixerElem = (Element) mixerList.item (0);

        // 1. Volume
        double volumeVal = 1.0;
        final NodeList volumeList = mixerElem.getElementsByTagName ("Volume");
        if (volumeList.getLength () > 0)
        {
            Element volElem = (Element) volumeList.item (0);
            Element manualElem = (Element) volElem.getElementsByTagName ("Manual").item (0);
            if (manualElem != null && manualElem.hasAttribute ("Value"))
                volumeVal = Double.parseDouble (manualElem.getAttribute ("Value"));
        }
        channel.volume = new RealParameter ();
        channel.volume.unit = Unit.LINEAR;
        channel.volume.value = Double.valueOf (volumeVal);
        if (volumeList.getLength () > 0)
            registerAutomationTargetId ((Element) volumeList.item (0), channel.volume, targetIdToParam);

        // 2. Panorama
        double panVal = 0.0;
        final NodeList panList = mixerElem.getElementsByTagName ("Pan");
        if (panList.getLength () > 0)
        {
            Element panElem = (Element) panList.item (0);
            Element manualElem = (Element) panElem.getElementsByTagName ("Manual").item (0);
            if (manualElem != null && manualElem.hasAttribute ("Value"))
                panVal = Double.parseDouble (manualElem.getAttribute ("Value"));
        }
        double normalizedPan = (panVal + 1.0) / 2.0;
        normalizedPan = Math.max (0.0, Math.min (1.0, normalizedPan));
        channel.pan = new RealParameter ();
        channel.pan.unit = Unit.NORMALIZED;
        channel.pan.value = Double.valueOf (normalizedPan);
        if (panList.getLength () > 0)
            registerAutomationTargetId ((Element) panList.item (0), channel.pan, targetIdToParam);

        // 3. Mute
        boolean isMuted = false;
        final NodeList speakerList = mixerElem.getElementsByTagName ("Speaker");
        if (speakerList.getLength () > 0)
        {
            Element spkElem = (Element) speakerList.item (0);
            Element manualElem = (Element) spkElem.getElementsByTagName ("Manual").item (0);
            if (manualElem != null && manualElem.hasAttribute ("Value"))
            {
                boolean speakerOn = Boolean.parseBoolean (manualElem.getAttribute ("Value"));
                isMuted = !speakerOn;
            }
        }
        channel.mute = new BoolParameter ();
        channel.mute.value = Boolean.valueOf (isMuted);

        // 4. Solo
        boolean isSolo = false;
        final NodeList soloList = mixerElem.getElementsByTagName ("SoloSink");
        if (soloList.getLength () > 0)
        {
            Element soloElem = (Element) soloList.item (0);
            if (soloElem.hasAttribute ("Value"))
                isSolo = Boolean.parseBoolean (soloElem.getAttribute ("Value"));
        }
        channel.solo = Boolean.valueOf (isSolo);

        // 5. Sends (filtrati sopra -infinito / automazione, clampati a 1.0 / 0 dB)
        parseTrackSends (mixerElem, channel, trackLane, trackName, returnChannels, envelopesByPointeeId);

        System.out.println ("[DEBUG-FLOW] Mixer per '" + trackName + "': Vol=" + volumeVal + " Pan=" + panVal + " Mute=" + isMuted + " Solo=" + isSolo);
    }

    // SIDECHAIN AUX HELPER
    private Channel resolveSidechainSourceChannel (final String targetVal,
                                                    final String displayName,
                                                    final Map<String, Channel> idToChannelMap,
                                                    final Map<String, Channel> nameToChannelMap)
    {
        if (targetVal != null && !targetVal.isBlank ())
        {
            // Esempio atteso: "AudioIn/Track.23/PostFxOut"
            final String[] parts = targetVal.trim ().split ("/");
            for (final String part : parts)
            {
                if (part.startsWith ("Track."))
                {
                    final String trackId = part.substring ("Track.".length ()).trim ();
                    if (!trackId.isEmpty () && idToChannelMap != null && idToChannelMap.containsKey (trackId))
                        return idToChannelMap.get (trackId);
                }
            }
        }

        if (displayName != null && !displayName.isBlank () && nameToChannelMap != null)
        {
            final String trimmed = displayName.trim ();
            if (nameToChannelMap.containsKey (trimmed))
                return nameToChannelMap.get (trimmed);

            // Gestisce eventuali prefissi tipo "2-Audio" se il nome traccia è "Audio"
            final int dashIdx = trimmed.indexOf ('-');
            if (dashIdx >= 0 && dashIdx + 1 < trimmed.length ())
            {
                final String stripped = trimmed.substring (dashIdx + 1).trim ();
                if (nameToChannelMap.containsKey (stripped))
                    return nameToChannelMap.get (stripped);
            }
        }

        return null;
    }

    // START TRACK SENDS CODE, MIGHT BE UNIFIED WITH PREVIOUS METHODS
    private static final double REAPER_AUX_MAX_LEVEL_DB = 12.0;

    /** Sidechain gain can be raised above unity up to the maximum of a Reaper send (+12 dB). */
    private static final double MAX_SIDECHAIN_GAIN_LINEAR = Math.pow (10.0, REAPER_AUX_MAX_LEVEL_DB / 20.0);

    private static double clampSidechainGainLinear (final double gain)
    {
        if (!Double.isFinite (gain))
            return 0.0;
        return Math.max (0.0, Math.min (MAX_SIDECHAIN_GAIN_LINEAR, gain));
    }

    /**
     * Calcola il valore da inserire in send.volume (con unit = Unit.LINEAR) affinché
     * ReaperCreator.convertVolume(..., 12) produca esattamente il guadagno lineare
     * desiderato in [0.0, +12 dB], senza modificare ReaperCreator.
     */
    private static double toReaperSendVolumeParamValue (final double rawLinearGain)
    {
        final double desiredLinear = clampSidechainGainLinear (rawLinearGain);
        if (desiredLinear <= 1e-9)
            return 0.0;

        final double desiredDb = 20.0 * Math.log10 (desiredLinear);
        final double compensatedDb = desiredDb - REAPER_AUX_MAX_LEVEL_DB;
        return Math.pow (10.0, compensatedDb / 20.0);
    }

    private Map<String, Points> collectAutomationEnvelopesByPointeeId (final Element root)
    {
        final Map<String, Points> result = new HashMap<> ();
        final NodeList envelopesList = root.getElementsByTagName ("AutomationEnvelope");

        for (int i = 0; i < envelopesList.getLength (); i++)
        {
            final Element envElem = (Element) envelopesList.item (i);
            final Element targetElem = findDirectChildElement (envElem, "EnvelopeTarget");
            final Element pointeeElem = targetElem != null ? findDirectChildElement (targetElem, "PointeeId") : null;
            if (pointeeElem == null || !pointeeElem.hasAttribute ("Value"))
                continue;

            final String pointeeId = pointeeElem.getAttribute ("Value").trim ();
            if (pointeeId.isEmpty ())
                continue;

            final Points points = new Points ();
            points.timeUnit = TimeUnit.BEATS;

            final NodeList floatEvents = envElem.getElementsByTagName ("FloatEvent");
            for (int e = 0; e < floatEvents.getLength (); e++)
            {
                final Element fe = (Element) floatEvents.item (e);
                if (!fe.hasAttribute ("Time") || !fe.hasAttribute ("Value"))
                    continue;

                final double eventTime = Double.parseDouble (fe.getAttribute ("Time"));
                if (eventTime < 0.0)
                    continue;

                final double eventValue = Double.parseDouble (fe.getAttribute ("Value"));
                if (!Double.isFinite (eventValue))
                    continue;

                final RealPoint pt = new RealPoint ();
                pt.time = Double.valueOf (eventTime);
                pt.value = Double.valueOf (eventValue);
                pt.interpolation = Interpolation.LINEAR;
                points.points.add (pt);
            }

            if (!points.points.isEmpty ())
                result.putIfAbsent (pointeeId, points);
        }

        return result;
    }

    private static boolean hasEnvelopeAboveThreshold (final Points envelope, final double threshold)
    {
        if (envelope == null || envelope.points == null)
            return false;

        for (final Object obj : envelope.points)
        {
            if (obj instanceof final RealPoint rp && rp.value != null)
            {
                final double v = rp.value.doubleValue ();
                if (Double.isFinite (v) && v > threshold)
                    return true;
            }
        }
        return false;
    }

    private static final double SEND_FLOOR_LINEAR = 0.00032; // ~ -70 dB floor in Ableton

    private static double normalizeSendEnvelopeGainLinear (final double rawGain)
    {
        if (!Double.isFinite (rawGain) || rawGain <= SEND_FLOOR_LINEAR)
            return 0.0;
        return Math.min (MAX_SEND_GAIN_LINEAR, rawGain);
    }

    private List<Channel> parseReturnTracks (final Element root,
                                                final Project project,
                                                final AbletonMediaFiles mediaFiles,
                                                final DawProjectContainer container,
                                                final double tempo,
                                                final File sourceFile)
        {
        final List<Channel> returnChannels = new ArrayList<> ();
        final NodeList returnTrackNodes = root.getElementsByTagName ("ReturnTrack");

        for (int i = 0; i < returnTrackNodes.getLength (); i++)
        {
            final Element retElem = (Element) returnTrackNodes.item (i);
            int retIndex = i + 1;

            String retName = "Return " + retIndex;
            final Element nameElem = findDirectChildElement (retElem, "Name");
            if (nameElem != null)
            {
                final Element effName = findDirectChildElement (nameElem, "EffectiveName");
                if (effName != null && effName.hasAttribute ("Value") && !effName.getAttribute ("Value").isBlank ())
                    retName = effName.getAttribute ("Value").trim ();
            }

            final Track retTrack = new Track ();
            retTrack.name = retName;
            retTrack.contentType = new ContentType[] { ContentType.AUDIO };

            retTrack.channel = new Channel ();
            retTrack.channel.name = retName;
            retTrack.channel.role = MixerRole.EFFECT_TRACK;
            retTrack.channel.audioChannels = Integer.valueOf (2);
            retTrack.channel.devices = new ArrayList<> ();
            retTrack.channel.sends = new ArrayList<> ();

            final Lanes retLane = new Lanes ();
            retLane.track = retTrack;
            retLane.timeUnit = TimeUnit.BEATS;
            retLane.lanes = new ArrayList<> ();

            final Clips retClips = new Clips ();
            retClips.timeUnit = TimeUnit.BEATS;
            retLane.lanes.add (retClips);

            final Map<String, RealParameter> targetIdToParam = new HashMap<> ();
            parseTrackMixer (retElem, retTrack.channel, retLane, retName, targetIdToParam, Collections.emptyList (), null);

            final Map<String, VstParamMapping> vstParamMappings = new HashMap<> ();
            parseTrackDevices (retElem, retTrack, 1000 + retIndex, mediaFiles, vstParamMappings, null);

            parseAudioClips (retElem, retClips, retName, tempo, sourceFile, mediaFiles, container);
            parseTrackEnvelopes (retElem, retLane, retTrack.channel, targetIdToParam, vstParamMappings, retName);

            project.structure.add (retTrack);
            if (project.arrangement != null && project.arrangement.lanes != null)
                project.arrangement.lanes.lanes.add (retLane);

            returnChannels.add (retTrack.channel);
            System.out.println ("[DEBUG-FLOW] ReturnTrack aggiunta: '" + retName + "' [idx=" + i + ", devices=" + retTrack.channel.devices.size () + "]");
        }

        return returnChannels;
    }

    private void parseTrackSends (final Element mixerElem,
                                  final Channel sourceChannel,
                                  final Lanes trackLane,
                                  final String trackName,
                                  final List<Channel> returnChannels,
                                  final Map<String, Points> envelopesByPointeeId)
    {
        if (mixerElem == null || sourceChannel == null || returnChannels == null || returnChannels.isEmpty ())
            return;

        final Element sendsElem = findDirectChildElement (mixerElem, "Sends");
        if (sendsElem == null)
            return;

        if (sourceChannel.sends == null)
            sourceChannel.sends = new ArrayList<> ();

        final NodeList holders = sendsElem.getElementsByTagName ("TrackSendHolder");
        for (int i = 0; i < holders.getLength (); i++)
        {
            final Element holder = (Element) holders.item (i);
            if (!holder.hasAttribute ("Id"))
                continue;

            final int sendIndex;
            try
            {
                sendIndex = Integer.parseInt (holder.getAttribute ("Id").trim ());
            }
            catch (final NumberFormatException _)
            {
                continue;
            }

            if (sendIndex < 0 || sendIndex >= returnChannels.size ())
                continue;

            final Element sendElem = findDirectChildElement (holder, "Send");
            if (sendElem == null)
                continue;

            double rawGainLinear = 0.0;
            final Double manualVal = parseOptionalDoubleChild (sendElem, "Manual");
            if (manualVal != null)
                rawGainLinear = manualVal.doubleValue ();

            double minGain = MIN_SEND_GAIN_THRESHOLD;
            final Element rangeElem = findDirectChildElement (sendElem, "MidiControllerRange");
            if (rangeElem != null)
            {
                final Double minVal = parseOptionalDoubleChild (rangeElem, "Min");
                if (minVal != null && Double.isFinite (minVal.doubleValue ()))
                    minGain = minVal.doubleValue ();
            }

            boolean enabled = true;
            final Element enabledElem = findDirectChildElement (holder, "EnabledByUser");
            if (enabledElem != null && enabledElem.hasAttribute ("Value"))
                enabled = Boolean.parseBoolean (enabledElem.getAttribute ("Value"));

            String targetId = null;
            final Element autoTargetElem = findDirectChildElement (sendElem, "AutomationTarget");
            if (autoTargetElem != null && autoTargetElem.hasAttribute ("Id"))
                targetId = autoTargetElem.getAttribute ("Id").trim ();

            final Points rawEnv = (targetId != null && !targetId.isEmpty () && envelopesByPointeeId != null)
                    ? envelopesByPointeeId.get (targetId)
                    : null;

            final double threshold = Math.max (MIN_SEND_GAIN_THRESHOLD, minGain + 1e-7);
            final boolean aboveManual = Double.isFinite (rawGainLinear) && rawGainLinear > threshold;
            final boolean aboveAutomated = hasEnvelopeAboveThreshold (rawEnv, threshold);

            if (!aboveManual && !aboveAutomated)
                continue;

            final Channel destChannel = returnChannels.get (sendIndex);
            final double clampedGain = clampSendGainLinear (rawGainLinear);

            final Send send = new Send ();
            send.destination = destChannel;
            send.type = SendType.POST;
            send.enable = new BoolParameter ();
            send.enable.value = Boolean.valueOf (enabled);

            send.volume = new RealParameter ();
            send.volume.unit = Unit.LINEAR;
            send.volume.min = Double.valueOf (0.0);
            send.volume.max = Double.valueOf (MAX_SEND_GAIN_LINEAR);
            send.volume.value = Double.valueOf (toReaperSendVolumeParamValue (clampedGain));

            sourceChannel.sends.add (send);

            if (rawEnv != null && !rawEnv.points.isEmpty () && trackLane != null)
            {
                final Points clampedEnv = new Points ();
                clampedEnv.timeUnit = TimeUnit.BEATS;
                clampedEnv.target = new AutomationTarget ();
                clampedEnv.target.parameter = send.volume;

                for (final Object obj : rawEnv.points)
                {
                    if (obj instanceof final RealPoint srcPt && srcPt.time != null && srcPt.value != null)
                    {
                        final RealPoint dstPt = new RealPoint ();
                        dstPt.time = srcPt.time;
                        dstPt.value = Double.valueOf (normalizeSendEnvelopeGainLinear (srcPt.value.doubleValue ()));
                        dstPt.interpolation = srcPt.interpolation != null ? srcPt.interpolation : Interpolation.LINEAR;
                        clampedEnv.points.add (dstPt);
                    }
                }

                if (!clampedEnv.points.isEmpty ())
                    trackLane.lanes.add (clampedEnv);
            }

            System.out.println ("[DEBUG-FLOW] Send aggiunto su '" + trackName + "' -> '" + destChannel.name
                    + "' [idx=" + sendIndex + ", rawGain=" + rawGainLinear + ", clampedGain=" + clampedGain
                    + ", enabled=" + enabled + "]");
        }
    }
    //END SENDS CODE

    private static void registerAutomationTargetId (final Element paramElem, final RealParameter parameter, final Map<String, RealParameter> targetIdToParam)
    {
        if (paramElem == null || parameter == null || targetIdToParam == null)
            return;

        final NodeList targetNodes = paramElem.getElementsByTagName ("AutomationTarget");
        if (targetNodes.getLength () > 0)
        {
            final Element targetElem = (Element) targetNodes.item (0);
            if (targetElem.hasAttribute ("Id"))
            {
                final String id = targetElem.getAttribute ("Id").trim ();
                if (!id.isEmpty ())
                    targetIdToParam.put (id, parameter);
            }
        }
    }

    private void parseTrackEnvelopes (final Element trackElem,
                                      final Lanes trackLane,
                                      final Channel channel,
                                      final Map<String, RealParameter> targetIdToParam,
                                      final Map<String, VstParamMapping> vstParamMappings,
                                      final String trackName)
    {
        final boolean hasMixerTargets = targetIdToParam != null && !targetIdToParam.isEmpty ();
        final boolean hasVstTargets = vstParamMappings != null && !vstParamMappings.isEmpty ();

        final NodeList envelopesList = trackElem.getElementsByTagName ("AutomationEnvelope");
        if (envelopesList.getLength () > 0 && !hasMixerTargets && !hasVstTargets)
        {
            System.out.println ("[DEBUG-FLOW] Traccia '" + trackName + "' ha " + envelopesList.getLength () + " AutomationEnvelope ma nessun target registrato.");
            return;
        }
        if (!hasMixerTargets && !hasVstTargets)
            return;

        for (int i = 0; i < envelopesList.getLength (); i++)
        {
            final Element envElem = (Element) envelopesList.item (i);

            final Element targetElem = findDirectChildElement (envElem, "EnvelopeTarget");
            final Element pointeeElem = targetElem != null ? findDirectChildElement (targetElem, "PointeeId") : null;
            if (pointeeElem == null || !pointeeElem.hasAttribute ("Value"))
                continue;

            final String pointeeId = pointeeElem.getAttribute ("Value").trim ();

            RealParameter targetParam = hasMixerTargets ? targetIdToParam.get (pointeeId) : null;
            final VstParamMapping vstMapping = (targetParam == null && hasVstTargets) ? vstParamMappings.get (pointeeId) : null;
            if (vstMapping != null)
                targetParam = vstMapping.parameter;

            if (targetParam == null)
            {
                System.out.println ("[DEBUG-FLOW] Envelope su '" + trackName + "' con PointeeId=" + pointeeId + " non associata a mixer o VST3.");
                continue;
            }

            final Points envelope = new Points ();
            envelope.timeUnit = TimeUnit.BEATS;
            if (vstMapping != null)
                envelope.unit = Unit.NORMALIZED;
            if (envelope.target == null)
                envelope.target = new AutomationTarget ();
            envelope.target.parameter = targetParam;

            final NodeList floatEvents = envElem.getElementsByTagName ("FloatEvent");
            for (int e = 0; e < floatEvents.getLength (); e++)
            {
                final Element fe = (Element) floatEvents.item (e);
                if (!fe.hasAttribute ("Time") || !fe.hasAttribute ("Value"))
                    continue;

                final double eventTime = Double.parseDouble (fe.getAttribute ("Time"));
                if (!Double.isFinite (eventTime) || eventTime < 0.0)
                    continue;

                double eventValue = Double.parseDouble (fe.getAttribute ("Value"));
                if (!Double.isFinite (eventValue))
                    continue;

                if (vstMapping != null)
                {
                    final double span = vstMapping.max - vstMapping.min;
                    if (Math.abs (span) > 1e-12)
                        eventValue = (eventValue - vstMapping.min) / span;
                    eventValue = Math.max (0.0, Math.min (1.0, eventValue));
                }
                else if (channel.pan != null && targetParam == channel.pan)
                {
                    eventValue = Math.max (-1.0, Math.min (1.0, eventValue));
                }

                final RealPoint pt = new RealPoint ();
                pt.time = Double.valueOf (eventTime);
                pt.value = Double.valueOf (eventValue);
                pt.interpolation = Interpolation.LINEAR;
                envelope.points.add (pt);
            }

            if (!envelope.points.isEmpty ())
            {
                trackLane.lanes.add (envelope);
                System.out.println ("[DEBUG-FLOW] Envelope aggiunta su '" + trackName + "' [PointeeId=" + pointeeId + ", paramID=" + targetParam.parameterID + "] con " + envelope.points.size () + " punti.");
            }
            else
            {
                System.out.println ("[DEBUG-FLOW] Envelope su '" + trackName + "' [PointeeId=" + pointeeId + "] senza punti validi (Time >= 0).");
            }
        }
    }

    private void parseTrackDevices (final Element trackElem,
                                    final Track track,
                                    final int trackIndex,
                                    final AbletonMediaFiles mediaFiles,
                                    final Map<String, VstParamMapping> vstParamMappings,
                                    final List<PendingSidechainLink> pendingSidechains)
    {
        final NodeList pluginDevices = trackElem.getElementsByTagName ("PluginDevice");
        for (int i = 0; i < pluginDevices.getLength (); i++)
        {
            final Element pluginDevElem = (Element) pluginDevices.item (i);
            final NodeList vst3InfoList = pluginDevElem.getElementsByTagName ("Vst3PluginInfo");
            if (vst3InfoList.getLength () == 0)
                continue;

            final Element vst3Info = (Element) vst3InfoList.item (0);

            String pluginName = null;
            final NodeList nameList = vst3Info.getElementsByTagName ("Name");
            for (int n = 0; n < nameList.getLength (); n++)
            {
                Element ne = (Element) nameList.item (n);
                if (ne.hasAttribute ("Value") && !ne.getAttribute ("Value").isBlank ())
                {
                    pluginName = ne.getAttribute ("Value");
                    break;
                }
            }

            if (pluginName == null || pluginName.isBlank ())
            {
                final NodeList userNames = pluginDevElem.getElementsByTagName ("UserName");
                if (userNames.getLength () > 0)
                {
                    Element ue = (Element) userNames.item (0);
                    if (ue.hasAttribute ("Value") && !ue.getAttribute ("Value").isBlank ())
                        pluginName = ue.getAttribute ("Value");
                }
            }

            if (pluginName == null || pluginName.isBlank ())
            {
                final NodeList browserPaths = pluginDevElem.getElementsByTagName ("BrowserContentPath");
                if (browserPaths.getLength () > 0)
                {
                    Element bpe = (Element) browserPaths.item (0);
                    if (bpe.hasAttribute ("Value"))
                    {
                        String bp = bpe.getAttribute ("Value");
                        int hashIdx = bp.indexOf ('#');
                        if (hashIdx >= 0)
                            pluginName = bp.substring (hashIdx + 1).replace ("%20", " ");
                    }
                }
            }

            if (pluginName == null || pluginName.isBlank ())
                pluginName = "VST3 Plugin";

            String deviceId = null;
            final NodeList branchList = pluginDevElem.getElementsByTagName ("BranchDeviceId");
            if (branchList.getLength () > 0)
            {
                Element be = (Element) branchList.item (0);
                if (be.hasAttribute ("Value"))
                {
                    String bv = be.getAttribute ("Value");
                    int lastColon = bv.lastIndexOf (':');
                    if (lastColon >= 0)
                    {
                        String rawId = bv.substring (lastColon + 1).replace ("-", "");
                        if (rawId.length () == 32)
                            deviceId = rawId.toUpperCase ();
                    }
                }
            }

            if (deviceId == null)
            {
                final NodeList uidList = vst3Info.getElementsByTagName ("Uid");
                if (uidList.getLength () > 0)
                {
                    Element uidElem = (Element) uidList.item (0);
                    long f0 = getFieldLong (uidElem, "Fields.0");
                    long f1 = getFieldLong (uidElem, "Fields.1");
                    long f2 = getFieldLong (uidElem, "Fields.2");
                    long f3 = getFieldLong (uidElem, "Fields.3");
                    deviceId = String.format ("%08X%08X%08X%08X", f0, f1, f2, f3);
                }
            }

            if (deviceId == null || deviceId.length () != 32)
                continue;

            int devType = 1;
            final NodeList devTypeList = vst3Info.getElementsByTagName ("DeviceType");
            if (devTypeList.getLength () > 0)
            {
                Element dtElem = (Element) devTypeList.item (0);
                if (dtElem.hasAttribute ("Value"))
                    devType = Integer.parseInt (dtElem.getAttribute ("Value"));
            }
            DeviceRole role = (devType == 1) ? DeviceRole.INSTRUMENT : DeviceRole.AUDIO_FX;

            final List<byte[]> chunks = new ArrayList<> ();
            final NodeList procStateList = pluginDevElem.getElementsByTagName ("ProcessorState");
            if (procStateList.getLength () > 0)
            {
                String hexText = procStateList.item (0).getTextContent ();
                byte[] procBytes = parseHexBinary (hexText);
                if (procBytes.length > 0)
                    chunks.add (procBytes);
            }

            final NodeList ctrlStateList = pluginDevElem.getElementsByTagName ("ControllerState");
            if (ctrlStateList.getLength () > 0)
            {
                String hexText = ctrlStateList.item (0).getTextContent ();
                byte[] ctrlBytes = parseHexBinary (hexText);
                if (ctrlBytes.length > 0)
                    chunks.add (ctrlBytes);
            }

            boolean isEnabled = true;
            final Element onElem = findDirectChildElement (pluginDevElem, "On");
            if (onElem != null)
            {
                final Element manualElem = findDirectChildElement (onElem, "Manual");
                if (manualElem != null && manualElem.hasAttribute ("Value"))
                    isEnabled = Boolean.parseBoolean (manualElem.getAttribute ("Value").trim ());
            }

            final Vst3Plugin vst3 = new Vst3Plugin ();
            vst3.deviceName = pluginName;
            vst3.deviceID = deviceId;
            vst3.deviceVendor = null;
            vst3.deviceRole = role;
            vst3.enabled = new BoolParameter ();
            vst3.enabled.value = Boolean.valueOf (isEnabled);

            if (!chunks.isEmpty ())
            {
                final String statePath = "plugins/track_" + trackIndex + "_plugin_" + (i + 1) + ".vstpreset";

                try
                {
                    final ByteArrayOutputStream baos = new ByteArrayOutputStream ();
                    new Vst3Preset ().write (baos, deviceId, chunks);
                    final byte[] vst3PresetBytes = baos.toByteArray ();

                    final Vst3Preset validator = new Vst3Preset ();
                    validator.read (new ByteArrayInputStream (vst3PresetBytes));

                    mediaFiles.addBytes (statePath, vst3PresetBytes);

                    vst3.state = new FileReference ();
                    vst3.state.path = statePath;
                    vst3.state.external = Boolean.FALSE;
                    System.out.println ("[DEBUG-FLOW] VST3 salvato con successo: " + pluginName + " [ID=" + deviceId + "] -> " + statePath + " (" + vst3PresetBytes.length + " bytes)");
                }
                catch (final Exception e)
                {
                    System.out.println ("[DEBUG-WARN] Preset non conforme scartato per evitare crash di Reaper: " + e.getMessage ());
                }
            }

            // Registrazione SideChain pendente (verrà risolta dopo aver mappato tutte le tracce)
            final Element sideChainElem = findDirectChildElement (pluginDevElem, "SideChain");
            if (sideChainElem != null && track.channel != null && pendingSidechains != null)
            {
                boolean scOn = false;
                final Element scOnOffElem = findDirectChildElement (sideChainElem, "OnOff");
                if (scOnOffElem != null)
                {
                    final Element scManualElem = findDirectChildElement (scOnOffElem, "Manual");
                    if (scManualElem != null && scManualElem.hasAttribute ("Value"))
                    {
                        final String rawOn = scManualElem.getAttribute ("Value").trim ();
                        if ("true".equalsIgnoreCase (rawOn) || "false".equalsIgnoreCase (rawOn))
                        {
                            scOn = Boolean.parseBoolean (rawOn);
                        }
                        else
                        {
                            try
                            {
                                scOn = Double.parseDouble (rawOn) > 0.5;
                            }
                            catch (final NumberFormatException _)
                            {
                                scOn = false;
                            }
                        }
                    }
                }

                if (scOn)
                {
                    final Element routedInputElem = findDirectChildElement (sideChainElem, "RoutedInput");
                    final Element routableElem = routedInputElem != null ? findDirectChildElement (routedInputElem, "Routable") : null;
                    final Element targetElem = routableElem != null ? findDirectChildElement (routableElem, "Target") : null;
                    final Element upperElem = routableElem != null ? findDirectChildElement (routableElem, "UpperDisplayString") : null;
                    final Element lowerElem = routedInputElem != null ? findDirectChildElement (routedInputElem, "LowerDisplayString") : null;
                    final Element lowerRoutableElem = lowerElem != null ? lowerElem : (routableElem != null ? findDirectChildElement (routableElem, "LowerDisplayString") : null);

                    double scGainLinear = 1.0;
                    if (routedInputElem != null)
                    {
                        final Element volElem = findDirectChildElement (routedInputElem, "Volume");
                        final Double manualGain = volElem != null ? parseOptionalDoubleChild (volElem, "Manual") : null;
                        if (manualGain != null && Double.isFinite (manualGain.doubleValue ()))
                            scGainLinear = clampSidechainGainLinear (manualGain.doubleValue ());
                    }

                    pendingSidechains.add (new PendingSidechainLink (
                            targetElem != null && targetElem.hasAttribute ("Value") ? targetElem.getAttribute ("Value").trim () : "",
                            upperElem != null && upperElem.hasAttribute ("Value") ? upperElem.getAttribute ("Value").trim () : "",
                            lowerRoutableElem != null && lowerRoutableElem.hasAttribute ("Value") ? lowerRoutableElem.getAttribute ("Value").trim () : "",
                            scGainLinear,
                            track.channel,
                            track.name,
                            pluginName,
                            vst3));
                }
            }

            // Estrazione parametri VST3 automatizzabili per questo PluginDevice
            int mappedParamsCount = 0;
            final NodeList floatParamNodes = pluginDevElem.getElementsByTagName ("PluginFloatParameter");
            for (int p = 0; p < floatParamNodes.getLength (); p++)
            {
                final Element paramElem = (Element) floatParamNodes.item (p);

                final Element paramIdElem = findDirectChildElement (paramElem, "ParameterId");
                if (paramIdElem == null || !paramIdElem.hasAttribute ("Value"))
                    continue;

                final int vstParamId;
                try
                {
                    vstParamId = Integer.parseInt (paramIdElem.getAttribute ("Value").trim ());
                }
                catch (final NumberFormatException _)
                {
                    continue;
                }

                final Element paramValueElem = findDirectChildElement (paramElem, "ParameterValue");
                final Element autoTargetElem = paramValueElem != null ? findDirectChildElement (paramValueElem, "AutomationTarget") : null;
                if (autoTargetElem == null || !autoTargetElem.hasAttribute ("Id"))
                    continue;

                final String pointeeId = autoTargetElem.getAttribute ("Id").trim ();
                if (pointeeId.isEmpty ())
                    continue;

                double minVal = 0.0;
                double maxVal = 1.0;
                boolean hasRange = false;

                final Element midiRangeElem = paramValueElem != null ? findDirectChildElement (paramValueElem, "MidiControllerRange") : null;
                if (midiRangeElem != null)
                {
                    final Double rMin = parseOptionalDoubleChild (midiRangeElem, "Min");
                    final Double rMax = parseOptionalDoubleChild (midiRangeElem, "Max");
                    if (rMin != null && rMax != null && rMax.doubleValue () > rMin.doubleValue ())
                    {
                        minVal = rMin.doubleValue ();
                        maxVal = rMax.doubleValue ();
                        hasRange = true;
                    }
                }

                if (!hasRange)
                {
                    final Element userRangeElem = findDirectChildElement (paramElem, "LastUserRange");
                    if (userRangeElem != null)
                    {
                        final Double rMin = parseOptionalDoubleChild (userRangeElem, "First");
                        final Double rMax = parseOptionalDoubleChild (userRangeElem, "Last");
                        if (rMin != null && rMax != null && rMax.doubleValue () > rMin.doubleValue ())
                        {
                            minVal = rMin.doubleValue ();
                            maxVal = rMax.doubleValue ();
                            hasRange = true;
                        }
                    }
                }

                final RealParameter vstParam = new RealParameter ();
                vstParam.parameterID = Integer.valueOf (vstParamId);
                vstParam.unit = Unit.NORMALIZED;
                vstParam.min = Double.valueOf (0.0);
                vstParam.max = Double.valueOf (1.0);

                vst3.automatedParameters.add (vstParam);
                mappedParamsCount++;

                if (vstParamMappings != null)
                    vstParamMappings.put (pointeeId, new VstParamMapping (vstParam, minVal, maxVal));
            }

            if (mappedParamsCount > 0)
                System.out.println ("[DEBUG-FLOW] Plugin '" + pluginName + "' registrati " + mappedParamsCount + " parametri VST3 automatizzabili.");

            track.channel.devices.add (vst3);
        }
    }

    private static long getFieldLong (final Element parent, final String tagName)
    {
        final NodeList list = parent.getElementsByTagName (tagName);
        if (list.getLength () > 0)
        {
            Element elem = (Element) list.item (0);
            if (elem.hasAttribute ("Value"))
                return Long.parseLong (elem.getAttribute ("Value"));
        }
        return 0L;
    }

    private static byte[] parseHexBinary (final String hexString)
    {
        if (hexString == null)
            return new byte[0];

        final String clean = hexString.replaceAll ("[^0-9a-fA-F]", "");
        final int len = clean.length ();
        final int evenLen = len - (len % 2);
        final byte[] data = new byte[evenLen / 2];

        for (int i = 0; i < evenLen; i += 2)
        {
            final int h = Character.digit (clean.charAt (i), 16);
            final int l = Character.digit (clean.charAt (i + 1), 16);
            if (h != -1 && l != -1)
                data[i / 2] = (byte) ((h << 4) + l);
        }
        return data;
    }

    private Element findDirectChildElement (final Element parent, final String tagName)
    {
        for (int i = 0; i < parent.getChildNodes ().getLength (); i++)
        {
            if (parent.getChildNodes ().item (i) instanceof Element)
            {
                final Element child = (Element) parent.getChildNodes ().item (i);
                if (tagName.equals (child.getTagName ()))
                    return child;
            }
        }
        return null;
    }

    private Double parseOptionalDoubleChild (final Element parent, final String tagName)
    {
        final Element elem = findDirectChildElement (parent, tagName);
        if (elem != null && elem.hasAttribute ("Value"))
            return Double.valueOf (Double.parseDouble (elem.getAttribute ("Value")));
        return null;
    }

    private List<Element> getMainLaneMidiClips (final Element trackElem)
    {
        final List<Element> result = new ArrayList<> ();

        final Element deviceChain = findDirectChildElement (trackElem, "DeviceChain");
        final Element mainSequencer = deviceChain != null ? findDirectChildElement (deviceChain, "MainSequencer") : null;
        final Element clipTimeable = mainSequencer != null ? findDirectChildElement (mainSequencer, "ClipTimeable") : null;
        final Element arrangerAutomation = clipTimeable != null ? findDirectChildElement (clipTimeable, "ArrangerAutomation") : null;
        final Element eventsElem = arrangerAutomation != null ? findDirectChildElement (arrangerAutomation, "Events") : null;

        if (eventsElem != null)
        {
            for (int i = 0; i < eventsElem.getChildNodes ().getLength (); i++)
            {
                if (eventsElem.getChildNodes ().item (i) instanceof Element)
                {
                    final Element child = (Element) eventsElem.getChildNodes ().item (i);
                    if ("MidiClip".equals (child.getTagName ()))
                        result.add (child);
                }
            }
            return result;
        }

        // Fallback solo se la struttura MainSequencer/ClipTimeable/ArrangerAutomation/Events non è presente
        final NodeList fallbackList = trackElem.getElementsByTagName ("MidiClip");
        for (int i = 0; i < fallbackList.getLength (); i++)
            result.add ((Element) fallbackList.item (i));

        return result;
    }

    private void parseMidiClips (final Element trackElem, final Clips trackClips, final String trackName)

    {
        final List<Element> midiClips = getMainLaneMidiClips (trackElem);
        for (int j = 0; j < midiClips.size (); j++)
        {
            final Element clipElem = midiClips.get (j);

            if (!clipElem.hasAttribute ("Time"))
                continue;

            final double timeBeats = Double.parseDouble (clipElem.getAttribute ("Time"));
            if (timeBeats < 0)
                continue;

            double currentStart = timeBeats;
            double currentEnd = timeBeats + 4.0;

            final Double parsedStart = parseOptionalDoubleChild (clipElem, "CurrentStart");
            if (parsedStart != null)
                currentStart = parsedStart.doubleValue ();

            final Double parsedEnd = parseOptionalDoubleChild (clipElem, "CurrentEnd");
            if (parsedEnd != null)
                currentEnd = parsedEnd.doubleValue ();

            final double clipDurationBeats = Math.max (0.001, currentEnd - currentStart);

            double loopStart = 0.0;
            double loopEnd = clipDurationBeats;
            boolean hasLoopStart = false;
            boolean hasLoopEnd = false;
            boolean isLoopOn = false;

            Element loopElem = findDirectChildElement (clipElem, "Loop");
            if (loopElem == null)
            {
                final NodeList loopNodes = clipElem.getElementsByTagName ("Loop");
                if (loopNodes.getLength () > 0)
                    loopElem = (Element) loopNodes.item (0);
            }

            if (loopElem != null)
            {
                final Element loopOnElem = findDirectChildElement (loopElem, "LoopOn");
                if (loopOnElem != null && loopOnElem.hasAttribute ("Value"))
                    isLoopOn = Boolean.parseBoolean (loopOnElem.getAttribute ("Value"));

                final Double parsedLoopStart = parseOptionalDoubleChild (loopElem, "LoopStart");
                if (parsedLoopStart != null)
                {
                    loopStart = parsedLoopStart.doubleValue ();
                    hasLoopStart = true;
                }

                final Double parsedLoopEnd = parseOptionalDoubleChild (loopElem, "LoopEnd");
                if (parsedLoopEnd != null)
                {
                    loopEnd = parsedLoopEnd.doubleValue ();
                    hasLoopEnd = true;
                }
            }

            String clipName = "MIDI Clip " + (j + 1);
            final Element nameElem = findDirectChildElement (clipElem, "Name");
            if (nameElem != null && nameElem.hasAttribute ("Value"))
                clipName = nameElem.getAttribute ("Value");

            final Clip clip = new Clip ();
            clip.name = clipName;
            clip.time = currentStart;
            clip.duration = Double.valueOf (clipDurationBeats);
            clip.contentTimeUnit = TimeUnit.BEATS;

            final boolean effectiveLoop = isLoopOn && hasLoopStart && hasLoopEnd && loopEnd > loopStart;
            if (effectiveLoop)
            {
                clip.loopStart = Double.valueOf (loopStart);
                clip.loopEnd = Double.valueOf (loopEnd);
                clip.playStart = Double.valueOf (loopStart);
                clip.playStop = Double.valueOf (loopEnd);
            }

            final Notes notesContent = new Notes ();
            notesContent.timeUnit = TimeUnit.BEATS;

            final NodeList keyTrackList = clipElem.getElementsByTagName ("KeyTrack");
            if (keyTrackList.getLength () > 0)
            {
                for (int k = 0; k < keyTrackList.getLength (); k++)
                {
                    final Element keyTrackElem = (Element) keyTrackList.item (k);
                    int midiKey = 60;
                    final Element midiKeyElem = findDirectChildElement (keyTrackElem, "MidiKey");
                    if (midiKeyElem != null && midiKeyElem.hasAttribute ("Value"))
                        midiKey = Integer.parseInt (midiKeyElem.getAttribute ("Value"));

                    final Element notesElem = findDirectChildElement (keyTrackElem, "Notes");
                    final NodeList noteEvents = notesElem != null
                        ? notesElem.getElementsByTagName ("MidiNoteEvent")
                        : keyTrackElem.getElementsByTagName ("MidiNoteEvent");

                    for (int n = 0; n < noteEvents.getLength (); n++)
                    {
                        final Element noteEvent = (Element) noteEvents.item (n);
                        addMidiNote (notesContent, noteEvent, midiKey);
                    }
                }
            }
            else
            {
                final NodeList noteEvents = clipElem.getElementsByTagName ("MidiNoteEvent");
                for (int n = 0; n < noteEvents.getLength (); n++)
                {
                    final Element noteEvent = (Element) noteEvents.item (n);
                    int midiKey = 60;
                    if (noteEvent.hasAttribute ("Key"))
                        midiKey = Integer.parseInt (noteEvent.getAttribute ("Key"));
                    addMidiNote (notesContent, noteEvent, midiKey);
                }
            }

            clip.content = notesContent;
            trackClips.clips.add (clip);
            System.out.println ("[DEBUG-MIDI] traccia=" + trackName
                + " | clip=" + clipName
                + " | time=" + clip.time
                + " | dur=" + clip.duration
                + " | loopOn=" + isLoopOn
                + " | effectiveLoop=" + effectiveLoop
                + " | loopStart=" + clip.loopStart
                + " | loopEnd=" + clip.loopEnd
                + " | playStart=" + clip.playStart
                + " | playStop=" + clip.playStop
                + " | notes=" + notesContent.notes.size ());
        }
    }

    private void addMidiNote (final Notes notesContent, final Element noteEvent, final int defaultKey)
    {
        double noteTime = 0.0;
        if (noteEvent.hasAttribute ("Time"))
            noteTime = Double.parseDouble (noteEvent.getAttribute ("Time"));

        double noteDuration = 1.0;
        if (noteEvent.hasAttribute ("Duration"))
            noteDuration = Double.parseDouble (noteEvent.getAttribute ("Duration"));

        double velocity = 100.0;
        if (noteEvent.hasAttribute ("Velocity"))
            velocity = Double.parseDouble (noteEvent.getAttribute ("Velocity"));

        double offVelocity = 64.0;
        if (noteEvent.hasAttribute ("OffVelocity"))
            offVelocity = Double.parseDouble (noteEvent.getAttribute ("OffVelocity"));

        boolean isEnabled = true;
        if (noteEvent.hasAttribute ("IsEnabled"))
            isEnabled = Boolean.parseBoolean (noteEvent.getAttribute ("IsEnabled"));

        if (!isEnabled)
            return;

        final Note note = new Note ();
        note.time = Double.valueOf (noteTime);
        note.duration = Double.valueOf (noteDuration);
        note.key = Integer.valueOf (defaultKey);
        note.channel = Integer.valueOf (0);
        note.velocity = Double.valueOf (velocity / 127.0);
        note.releaseVelocity = Double.valueOf (offVelocity / 127.0);

        notesContent.notes.add (note);
    }

    private List<Element> getMainLaneAudioClips (final Element trackElem)
    {
        final List<Element> result = new ArrayList<> ();

        final Element deviceChain = findDirectChildElement (trackElem, "DeviceChain");
        final Element mainSequencer = deviceChain != null ? findDirectChildElement (deviceChain, "MainSequencer") : null;
        final Element sampleElem = mainSequencer != null ? findDirectChildElement (mainSequencer, "Sample") : null;
        final Element arrangerAutomation = sampleElem != null ? findDirectChildElement (sampleElem, "ArrangerAutomation") : null;
        final Element eventsElem = arrangerAutomation != null ? findDirectChildElement (arrangerAutomation, "Events") : null;

        if (eventsElem != null)
        {
            for (int i = 0; i < eventsElem.getChildNodes ().getLength (); i++)
            {
                if (eventsElem.getChildNodes ().item (i) instanceof Element)
                {
                    final Element child = (Element) eventsElem.getChildNodes ().item (i);
                    if ("AudioClip".equals (child.getTagName ()))
                        result.add (child);
                }
            }
            return result;
        }

        // Fallback solo se la struttura MainSequencer/Sample/ArrangerAutomation/Events non è presente
        final NodeList fallbackList = trackElem.getElementsByTagName ("AudioClip");
        for (int i = 0; i < fallbackList.getLength (); i++)
            result.add ((Element) fallbackList.item (i));

        return result;
    }

    private void parseAudioClips (final Element trackElem, final Clips trackClips, final String trackName, final double tempo, final File sourceFile, final AbletonMediaFiles mediaFiles, final DawProjectContainer container)
    {
        final List<Element> audioClips = getMainLaneAudioClips (trackElem);
        for (int j = 0; j < audioClips.size (); j++)
        {
            final Element clipElem = audioClips.get (j);

            if (!clipElem.hasAttribute ("Time"))
                continue;

            final double timeBeats = Double.parseDouble (clipElem.getAttribute ("Time"));
            if (timeBeats < 0)
                continue;

            double currentStart = timeBeats;
            double currentEnd = timeBeats;

            final Double parsedStart = parseOptionalDoubleChild (clipElem, "CurrentStart");
            if (parsedStart != null)
                currentStart = parsedStart.doubleValue ();

            final Double parsedEnd = parseOptionalDoubleChild (clipElem, "CurrentEnd");
            if (parsedEnd != null)
                currentEnd = parsedEnd.doubleValue ();

            final double clipDurationBeats = Math.max (0.001, currentEnd - currentStart);

            double loopStart = 0.0;
            double outMarkerSeconds = clipDurationBeats * (60.0 / tempo);
            boolean isLoopOn = false;

            Element loopElem = findDirectChildElement (clipElem, "Loop");
            if (loopElem == null)
            {
                final NodeList loopNodes = clipElem.getElementsByTagName ("Loop");
                if (loopNodes.getLength () > 0)
                    loopElem = (Element) loopNodes.item (0);
            }

            if (loopElem != null)
            {
                final Element loopOnElem = findDirectChildElement (loopElem, "LoopOn");
                if (loopOnElem != null && loopOnElem.hasAttribute ("Value"))
                    isLoopOn = Boolean.parseBoolean (loopOnElem.getAttribute ("Value"));

                final Double parsedLoopStart = parseOptionalDoubleChild (loopElem, "LoopStart");
                if (parsedLoopStart != null)
                    loopStart = parsedLoopStart.doubleValue ();

                final Double parsedOutMarker = parseOptionalDoubleChild (loopElem, "OutMarker");
                if (parsedOutMarker != null)
                    outMarkerSeconds = parsedOutMarker.doubleValue ();
            }

            int sampleRate = 44100;
            String mediaID = null;
            final NodeList sampleRefs = clipElem.getElementsByTagName ("SampleRef");
            if (sampleRefs.getLength () > 0)
            {
                final Element sampleRef = (Element) sampleRefs.item (0);
                final Element srElem = (Element) sampleRef.getElementsByTagName ("DefaultSampleRate").item (0);
                if (srElem != null && srElem.hasAttribute ("Value"))
                    sampleRate = Integer.parseInt (srElem.getAttribute ("Value"));

                final Element fileRef = (Element) sampleRef.getElementsByTagName ("FileRef").item (0);
                if (fileRef != null)
                {
                    final Element pathElem = (Element) fileRef.getElementsByTagName ("Path").item (0);
                    if (pathElem != null && pathElem.hasAttribute ("Value"))
                    {
                        final String path = pathElem.getAttribute ("Value");
                        final File mediaFile = mediaFiles.resolvePath (path, sourceFile);
                        if (mediaFile != null)
                        {
                            mediaID = "samples/" + mediaFile.getName ();
                            mediaFiles.add (mediaID, mediaFile);
                            System.out.println ("[DEBUG-FLOW] Media aggiunto: " + mediaID + " -> " + mediaFile.getAbsolutePath ());
                        }
                    }
                }
            }

            final double secondsPerBeat = 60.0 / tempo;
            final double clipDurationSeconds = clipDurationBeats * secondsPerBeat;
            final double playStartSeconds = Math.max (0.0, loopStart * secondsPerBeat);
            final double playStopSeconds = playStartSeconds + clipDurationSeconds;

            final Clip clip = new Clip ();
            clip.name = "Clip " + (j + 1);
            clip.time = currentStart;
            clip.duration = Double.valueOf (clipDurationBeats);
            clip.contentTimeUnit = TimeUnit.SECONDS;
            clip.playStart = Double.valueOf (playStartSeconds);
            clip.playStop = Double.valueOf (playStopSeconds);

            if (isLoopOn)
            {
                clip.loopStart = Double.valueOf (playStartSeconds);
                clip.loopEnd = Double.valueOf (playStopSeconds);
            }

            final Audio audioContent = new Audio ();
            audioContent.timeUnit = TimeUnit.SECONDS;
            audioContent.sampleRate = sampleRate;
            audioContent.channels = 2;
            audioContent.duration = Math.max (playStopSeconds, outMarkerSeconds);

            if (mediaID != null)
            {
                audioContent.file = new FileReference ();
                audioContent.file.path = mediaID;
                audioContent.file.external = Boolean.FALSE;
            }

            clip.content = audioContent;
            trackClips.clips.add (clip);
            System.out.println ("[DEBUG-FLOW] Clip Audio aggiunta a traccia " + trackName + ": time=" + currentStart + " durBeats=" + clipDurationBeats + " playStartSec=" + playStartSeconds);
        }
    }

    private double beatToSecondsWithTempoEnvelope (final double targetBeat,
                                                   final double baseTempo,
                                                   final Points tempoEnvelope)
    {
        final double safeBeat = Math.max (0.0, targetBeat);
        final double safeBaseTempo = (Double.isFinite (baseTempo) && baseTempo > 0.0) ? baseTempo : 120.0;

        if (tempoEnvelope == null || tempoEnvelope.points == null || tempoEnvelope.points.isEmpty ())
            return safeBeat * 60.0 / safeBaseTempo;

        final List<RealPoint> tempoPoints = new ArrayList<> ();
        for (final Object obj : tempoEnvelope.points)
        {
            if (obj instanceof final RealPoint rp && rp.time != null && rp.value != null
                    && Double.isFinite (rp.time.doubleValue ()) && Double.isFinite (rp.value.doubleValue ())
                    && rp.value.doubleValue () > 0.0)
            {
                tempoPoints.add (rp);
            }
        }

        if (tempoPoints.isEmpty ())
            return safeBeat * 60.0 / safeBaseTempo;

        tempoPoints.sort ((a, b) -> Double.compare (a.time.doubleValue (), b.time.doubleValue ()));

        double curBeat = 0.0;
        double curSec = 0.0;
        double curBpm = safeBaseTempo;
        Interpolation prevInterp = Interpolation.LINEAR;

        for (final RealPoint tp : tempoPoints)
        {
            final double ptBeat = Math.max (0.0, tp.time.doubleValue ());
            final double ptBpm = tp.value.doubleValue ();

            if (safeBeat <= ptBeat)
            {
                final double delta = Math.max (0.0, safeBeat - curBeat);
                if (delta <= 0.0)
                    return curSec;

                final double segSpan = ptBeat - curBeat;
                if (prevInterp == Interpolation.LINEAR && segSpan > 1e-9 && Math.abs (ptBpm - curBpm) > 1e-9)
                {
                    final double ratio = delta / segSpan;
                    final double bpmAtTarget = curBpm + ratio * (ptBpm - curBpm);
                    final double avgBpm = 0.5 * (curBpm + bpmAtTarget);
                    return curSec + (delta * 60.0) / avgBpm;
                }
                return curSec + (delta * 60.0) / curBpm;
            }

            final double delta = ptBeat - curBeat;
            if (delta > 0.0)
            {
                if (prevInterp == Interpolation.LINEAR && Math.abs (ptBpm - curBpm) > 1e-9)
                {
                    final double avgBpm = 0.5 * (curBpm + ptBpm);
                    curSec += (delta * 60.0) / avgBpm;
                }
                else
                {
                    curSec += (delta * 60.0) / curBpm;
                }
            }

            curBeat = ptBeat;
            curBpm = ptBpm;
            prevInterp = tp.interpolation != null ? tp.interpolation : Interpolation.LINEAR;
        }

        final double remainingBeats = Math.max (0.0, safeBeat - curBeat);
        return curSec + (remainingBeats * 60.0) / curBpm;
    }

    private void convertVst3EnvelopesToSeconds (final Lanes lanes,
                                               final double baseTempo,
                                               final Points tempoEnvelope)
    {
        if (lanes == null || lanes.lanes == null || tempoEnvelope == null || tempoEnvelope.points.isEmpty ())
            return;

        for (final Object timelineObj : lanes.lanes)
        {
            if (timelineObj instanceof final Lanes nestedLanes)
            {
                convertVst3EnvelopesToSeconds (nestedLanes, baseTempo, tempoEnvelope);
            }
            else if (timelineObj instanceof final Points env && env.target != null && env.target.parameter != null)
            {
                if (env.timeUnit != TimeUnit.BEATS || env.points == null || env.points.isEmpty ())
                    continue;

                boolean isVst3Param = false;
                if (lanes.track != null && lanes.track.channel != null && lanes.track.channel.devices != null)
                {
                    for (final Object devObj : lanes.track.channel.devices)
                    {
                        if (devObj instanceof final Vst3Plugin vst3 && vst3.automatedParameters != null
                                && vst3.automatedParameters.contains (env.target.parameter))
                        {
                            isVst3Param = true;
                            break;
                        }
                    }
                }

                if (!isVst3Param)
                    continue;

                for (final Object ptObj : env.points)
                {
                    if (ptObj instanceof final RealPoint rp && rp.time != null && Double.isFinite (rp.time.doubleValue ()))
                    {
                        final double sec = beatToSecondsWithTempoEnvelope (rp.time.doubleValue (), baseTempo, tempoEnvelope);
                        rp.time = Double.valueOf (sec);
                    }
                }

                env.timeUnit = TimeUnit.SECONDS;
                System.out.println ("[DEBUG-FLOW] Envelope VST3 convertita in SECONDS con " + env.points.size () + " punti.");
            }
        }
    }



    private String findTempoAutomationTargetId (final Element root)
    {
        final NodeList tempoNodes = root.getElementsByTagName ("Tempo");
        for (int i = 0; i < tempoNodes.getLength (); i++)
        {
            final Element tempoElem = (Element) tempoNodes.item (i);
            final NodeList targetNodes = tempoElem.getElementsByTagName ("AutomationTarget");
            if (targetNodes.getLength () > 0)
            {
                final Element targetElem = (Element) targetNodes.item (0);
                if (targetElem.hasAttribute ("Id"))
                {
                    final String id = targetElem.getAttribute ("Id").trim ();
                    if (!id.isEmpty ())
                        return id;
                }
            }
        }
        return null;
    }

    private static boolean isBeatOnGrid (final double beat, final double gridStep)
    {
        if (!Double.isFinite (beat) || gridStep <= 0.0)
            return false;
        final double steps = beat / gridStep;
        final double nearestStep = Math.rint (steps);
        return Math.abs (steps - nearestStep) <= 1e-4;
    }

    private double findNextOnGridBeat (final List<RealPoint> sortedPoints,
                                       final int fromIndex,
                                       final double fallbackBeat,
                                       final double gridStep)
    {
        for (int idx = fromIndex + 1; idx < sortedPoints.size (); idx++)
        {
            final double candidate = sortedPoints.get (idx).time.doubleValue ();
            if (isBeatOnGrid (candidate, gridStep))
                return candidate;
        }
        return fallbackBeat;
    }

    private double computeSecondsAtBeat (final double targetBeat,
                                         final double startBeat,
                                         final double startSeconds,
                                         final double startBpm,
                                         final double endBeat,
                                         final double endBpm)
    {
        final double clampedBeat = Math.max (startBeat, Math.min (endBeat, targetBeat));
        final double deltaBeats = clampedBeat - startBeat;
        if (deltaBeats <= 0.0)
            return startSeconds;

        final double spanBeats = endBeat - startBeat;
        final double effectiveBpm;
        if (spanBeats > 1e-9 && Math.abs (endBpm - startBpm) > 1e-9)
        {
            final double ratio = deltaBeats / spanBeats;
            final double bpmAtTarget = startBpm + ratio * (endBpm - startBpm);
            effectiveBpm = 0.5 * (startBpm + bpmAtTarget);
        }
        else
        {
            effectiveBpm = startBpm;
        }

        return startSeconds + (deltaBeats * 60.0) / effectiveBpm;
    }

    private void parseTempoAutomation (final Element root, final Element mainTrackElem, final Project project)
    {
        if (project.transport == null || project.transport.tempo == null)
            return;

        final String tempoPointeeId = findTempoAutomationTargetId (root);
        if (tempoPointeeId == null)
        {
            System.out.println ("[DEBUG-FLOW] Nessun AutomationTarget Id trovato per Tempo.");
            return;
        }

        final Element searchScope = mainTrackElem != null ? mainTrackElem : root;
        final NodeList envelopesList = searchScope.getElementsByTagName ("AutomationEnvelope");

        for (int i = 0; i < envelopesList.getLength (); i++)
        {
            final Element envElem = (Element) envelopesList.item (i);
            final Element targetElem = findDirectChildElement (envElem, "EnvelopeTarget");
            final Element pointeeElem = targetElem != null ? findDirectChildElement (targetElem, "PointeeId") : null;
            if (pointeeElem == null || !pointeeElem.hasAttribute ("Value"))
                continue;

            final String pointeeId = pointeeElem.getAttribute ("Value").trim ();
            if (!tempoPointeeId.equals (pointeeId))
                continue;

            final List<RealPoint> parsedPoints = new ArrayList<> ();
            final NodeList floatEvents = envElem.getElementsByTagName ("FloatEvent");
            for (int e = 0; e < floatEvents.getLength (); e++)
            {
                final Element fe = (Element) floatEvents.item (e);
                if (!fe.hasAttribute ("Time") || !fe.hasAttribute ("Value"))
                    continue;

                final double eventTime = Double.parseDouble (fe.getAttribute ("Time"));
                if (!Double.isFinite (eventTime) || eventTime < 0.0)
                    continue;

                final double bpmValue = Double.parseDouble (fe.getAttribute ("Value"));
                if (!Double.isFinite (bpmValue) || bpmValue < 20.0 || bpmValue > 999.0)
                    continue;

                final RealPoint pt = new RealPoint ();
                pt.time = Double.valueOf (eventTime);
                pt.value = Double.valueOf (bpmValue);
                pt.interpolation = Interpolation.LINEAR;
                parsedPoints.add (pt);
            }

            if (parsedPoints.isEmpty ())
                return;

            parsedPoints.sort ((a, b) -> Double.compare (a.time.doubleValue (), b.time.doubleValue ()));

            final double baseTempo = (project.transport.tempo.value != null && project.transport.tempo.value.doubleValue () > 0.0)
                    ? project.transport.tempo.value.doubleValue ()
                    : parsedPoints.get (0).value.doubleValue ();

            final double gridStep = 1.0;

            final List<RealPoint> alignedPoints = new ArrayList<> ();
            double prevBeat = 0.0;
            double prevSeconds = 0.0;
            double prevBpm = baseTempo;

            if (parsedPoints.get (0).time.doubleValue () > 0.0)
            {
                final RealPoint startPt = new RealPoint ();
                startPt.time = Double.valueOf (0.0);
                startPt.value = Double.valueOf (baseTempo);
                startPt.interpolation = Interpolation.LINEAR;
                alignedPoints.add (startPt);
            }

            for (int pIdx = 0; pIdx < parsedPoints.size (); pIdx++)
            {
                final RealPoint pt = parsedPoints.get (pIdx);
                final double t = pt.time.doubleValue ();
                final double bpm = pt.value.doubleValue ();

                final double effectiveTime;
                if (isBeatOnGrid (t, gridStep))
                {
                    effectiveTime = t;
                }
                else
                {
                    // Conserva il beat originale per non alterare i millisecondi e i segmenti adiacenti
                    findNextOnGridBeat (parsedPoints, pIdx, t, gridStep);
                    effectiveTime = t;
                }

                final double finalSeconds = (effectiveTime > prevBeat)
                        ? computeSecondsAtBeat (effectiveTime, prevBeat, prevSeconds, prevBpm, effectiveTime, bpm)
                        : prevSeconds;

                final RealPoint outPt = new RealPoint ();
                outPt.time = Double.valueOf (effectiveTime);
                outPt.value = pt.value;
                outPt.interpolation = Interpolation.LINEAR;

                if (!alignedPoints.isEmpty ())
                {
                    final RealPoint prevOut = alignedPoints.get (alignedPoints.size () - 1);
                    if (Math.abs (prevOut.time.doubleValue () - outPt.time.doubleValue ()) < 1e-9)
                    {
                        prevOut.value = outPt.value;
                        prevOut.interpolation = Interpolation.LINEAR;
                        prevBeat = effectiveTime;
                        prevSeconds = finalSeconds;
                        prevBpm = bpm;
                        continue;
                    }
                }

                alignedPoints.add (outPt);
                prevBeat = effectiveTime;
                prevSeconds = finalSeconds;
                prevBpm = bpm;
            }

            final Points tempoEnvelope = new Points ();
            tempoEnvelope.unit = Unit.BPM;
            tempoEnvelope.timeUnit = TimeUnit.BEATS;
            tempoEnvelope.target = new AutomationTarget ();
            tempoEnvelope.target.parameter = project.transport.tempo;
            tempoEnvelope.points.addAll (alignedPoints);

            if (project.arrangement != null)
                project.arrangement.tempoAutomation = tempoEnvelope;

            System.out.println ("[DEBUG-FLOW] Tempo automation aggiunta [PointeeId=" + pointeeId + "] con " + tempoEnvelope.points.size () + " punti.");
            return;
        }
    }
}