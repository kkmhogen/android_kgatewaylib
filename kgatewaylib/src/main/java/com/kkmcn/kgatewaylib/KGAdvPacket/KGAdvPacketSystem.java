package com.kkmcn.kgatewaylib.KGAdvPacket;

import android.annotation.SuppressLint;

import com.kkmcn.kgatewaylib.KGUtility;

public class KGAdvPacketSystem extends KGAdvPacketBase{

    public final static int MIN_ADV_PACKET_LEN = 18;

    private String firmwareVersion;

    private String hardwareVersion;

    private String IPAddress;

    private Integer model;

    private String macAddress;

    public int getAdvType()
    {
        return KGAdvType.System;
    }

    public Integer getModel(){return model;}

    public String getMacAddress(){return macAddress;}

    public String getIPAddress() {
        return IPAddress;
    }

    public String getHardwareVersion() {
        return hardwareVersion;
    }

    public String getFirmwareVersion() {
        return firmwareVersion;
    }
    @SuppressLint("DefaultLocale")
    public boolean parseAdvPacket(byte[] beaconData)
    {
        super.parseAdvPacket(beaconData);

        int nSrvIndex = 1; //skip device tag

        //model
        model = beaconData[nSrvIndex++] & 0xFF;

        //hardware version
        hardwareVersion = String.format("v%d.%d",
                (beaconData[nSrvIndex] & 0xFF),(beaconData[nSrvIndex+1] & 0xFF));
        nSrvIndex += 2;

        //firmware version
        firmwareVersion = String.format("v%d.%d",
                (beaconData[nSrvIndex] & 0xFF),(beaconData[nSrvIndex+1] & 0xFF));
        nSrvIndex += 2;

        //mac address
        byte[] byAddress = new byte[6];
        System.arraycopy(beaconData, nSrvIndex, byAddress, 0, 6);
        macAddress = KGUtility.bytesToMacString(byAddress);
        nSrvIndex += 6;

        byte[] ipAddress = new byte[4];
        System.arraycopy(beaconData, nSrvIndex, ipAddress, 0, 4);
        IPAddress = KGUtility.bytesToIPString(ipAddress);

        return true;
    }
}
