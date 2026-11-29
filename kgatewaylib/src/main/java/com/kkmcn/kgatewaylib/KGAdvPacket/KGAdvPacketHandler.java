package com.kkmcn.kgatewaylib.KGAdvPacket;

import android.bluetooth.le.ScanRecord;
import android.util.Log;

import com.kkmcn.kgatewaylib.KGUtility;

import java.util.HashMap;


public class KGAdvPacketHandler {
    private static final int MIN_SYSTEM_ADV_LEN = 16;
    private static final String LOG_TAG = "KGAdvPacketHandler";

    private Integer batteryPercent;

    private int filterAdvType;

    private final HashMap<String, KGAdvPacketBase> mAdvPackets;

    static private final HashMap<String, Class> kbAdvPacketTypeObjects = new HashMap<>(1);

    static{
        kbAdvPacketTypeObjects.put(String.valueOf(KGAdvType.System), KGAdvPacketSystem.class);
    }

    public KGAdvPacketHandler()
    {
        mAdvPackets = new HashMap<>(5);
    }

    public void setAdvTypeFilter(int filterAdvType) {
        this.filterAdvType = filterAdvType;
    }

    public Integer getBatteryPercent() {
        return batteryPercent;
    }

    public KGAdvPacketBase getAdvPacket(int nAdvType)
    {
        return mAdvPackets.get(String.valueOf(nAdvType));
    }

    public void removeAdvPacket()
    {
        this.mAdvPackets.clear();
    }

    public static KGAdvPacketBase createAdvPacketByType(int type)
    {
        KGAdvPacketBase advPacket = null;
        Class classNewObj = kbAdvPacketTypeObjects.get(String.valueOf(type));
        try {
            if (classNewObj != null) {
                advPacket = (KGAdvPacketBase) classNewObj.newInstance();
            }
        } catch (Exception except) {
            except.printStackTrace();
            Log.e(LOG_TAG, "create adv packet class failed");
            return advPacket;
        }
        return advPacket;
    }
    public boolean parseAdvPacket(ScanRecord record, int rssi) {
        int nAdvType = KGAdvType.AdvNull;
        byte[] beaconData = null;
        boolean bParseDataRslt = false;

        if (record.getManufacturerSpecificData() != null) {
            beaconData = record.getManufacturerSpecificData(KGUtility.KKM_MANUFACTURE_ID);
            if (beaconData != null && beaconData[0] == 0x24 && beaconData.length >= MIN_SYSTEM_ADV_LEN) {
                nAdvType = KGAdvType.System;
            }
        }

        String strAdvTypeKey = String.valueOf(nAdvType);
        KGAdvPacketBase advPacket = mAdvPackets.get(strAdvTypeKey);

        boolean bNewObj = false;
        if (advPacket == null) {
            Class classNewObj = kbAdvPacketTypeObjects.get(strAdvTypeKey);
            try {
                if (classNewObj != null) {
                    advPacket = (KGAdvPacketBase) classNewObj.newInstance();
                }
            } catch (Exception except) {
                Log.e(LOG_TAG, "create adv packet class failed");
                return false;
            }
            bNewObj = true;
        }

        if (advPacket != null && advPacket.parseAdvPacket(beaconData)) {
            advPacket.updateBasicInfo(rssi);
            if (bNewObj) {
                mAdvPackets.put(strAdvTypeKey, advPacket);
            }
            bParseDataRslt = true;
        }

        return bParseDataRslt;
    }
}
