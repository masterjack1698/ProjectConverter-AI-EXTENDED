// Written by Jürgen Moßgraber - mossgrabers.de
// (c) 2021-2026
// Licensed under LGPLv3 - http://www.gnu.org/licenses/lgpl-3.0.txt

package de.mossgrabers.projectconverter.core;

import java.util.IdentityHashMap;
import java.util.Map;

import com.bitwig.dawproject.Send;
import com.bitwig.dawproject.device.Device;


/**
 * Optional, format independent routing hints which cannot be expressed in a DAWproject (e.g.
 * side-chain inputs of devices). A source format can fill them in, a destination format can use
 * them if it supports it and ignore them otherwise. The hints are not stored in the dawproject
 * file. All channel numbers are zero based and denote the first channel of a stereo pair (e.g. 2
 * means channels 3/4).
 *
 * @author Jürgen Moßgraber
 */
public class RoutingHints
{
    private final Map<Device, Integer> deviceSidechainChannels = new IdentityHashMap<> ();
    private final Map<Send, Integer>   sendDestinationChannels = new IdentityHashMap<> ();


    /**
     * Set the channel of the destination channel on which the side-chain input of a device
     * expects its signal.
     *
     * @param device The device with the side-chain input
     * @param firstChannel The first channel (zero based) of the stereo pair
     */
    public void setSidechainChannel (final Device device, final int firstChannel)
    {
        this.deviceSidechainChannels.put (device, Integer.valueOf (firstChannel));
    }


    /**
     * Get the channel on which the side-chain input of a device expects its signal.
     *
     * @param device The device
     * @return The first channel (zero based) of the stereo pair or null if the device has no
     *         side-chain input
     */
    public Integer getSidechainChannel (final Device device)
    {
        return this.deviceSidechainChannels.get (device);
    }


    /**
     * Set the channel of the destination channel on which a send delivers its signal.
     *
     * @param send The send
     * @param firstChannel The first channel (zero based) of the stereo pair
     */
    public void setSendDestinationChannel (final Send send, final int firstChannel)
    {
        this.sendDestinationChannels.put (send, Integer.valueOf (firstChannel));
    }


    /**
     * Get the channel of the destination channel on which a send delivers its signal.
     *
     * @param send The send
     * @return The first channel (zero based) of the stereo pair or null if not specified
     */
    public Integer getSendDestinationChannel (final Send send)
    {
        return this.sendDestinationChannels.get (send);
    }
}
