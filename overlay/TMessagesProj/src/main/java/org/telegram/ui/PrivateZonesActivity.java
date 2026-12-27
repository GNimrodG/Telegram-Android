package org.telegram.ui;

import static org.telegram.messenger.LocaleController.getString;

import android.view.View;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.PrivateZones;
import org.telegram.messenger.R;
import org.telegram.messenger.WaitingLocationShares;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;
import java.util.List;

/** Settings > Privacy and Security > Private Zones: the list of {@link PrivateZones}. */
public class PrivateZonesActivity extends UniversalFragment {

    private static final int BUTTON_ADD = 1;
    private static final int BUTTON_WAITING = 2;
    private static final int FIRST_ZONE = 100;

    @Override
    protected CharSequence getTitle() {
        return getString(R.string.PrivateZones);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        String waiting = WaitingLocationShares.getChatNames();
        if (waiting != null) {
            items.add(UItem.asButton(BUTTON_WAITING, R.drawable.msg_location, getString(R.string.PrivateZoneWaitingTitle)));
            items.add(UItem.asShadow(LocaleController.formatString(R.string.PrivateZoneWaitingText, waiting)));
        }
        List<PrivateZones.Zone> zones = PrivateZones.getZones();
        for (int i = 0; i < zones.size(); i++) {
            PrivateZones.Zone zone = zones.get(i);
            String value = zone.enabled ? LocaleController.formatDistance(zone.radius, 2) : getString(R.string.PrivateZoneOff);
            items.add(UItem.asButton(FIRST_ZONE + i, R.drawable.msg_location, zone.name, value));
        }
        items.add(UItem.asButton(BUTTON_ADD, R.drawable.msg_add, getString(R.string.PrivateZoneAdd)).accent());
        items.add(UItem.asShadow(getString(R.string.PrivateZonesInfo)));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == BUTTON_ADD) {
            presentFragment(new PrivateZoneEditActivity(null));
            return;
        }
        if (item.id == BUTTON_WAITING) {
            showDialog(new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                    .setTitle(getString(R.string.PrivateZoneWaitingTitle))
                    .setMessage(getString(R.string.PrivateZoneWaitingCancelText))
                    .setPositiveButton(getString(R.string.PrivateZoneWaitingCancel), (dialog, which) -> {
                        WaitingLocationShares.cancelAll();
                        listView.adapter.update(true);
                    })
                    .setNegativeButton(getString(R.string.PrivateZoneWaitingKeep), null)
                    .create());
            return;
        }
        int index = item.id - FIRST_ZONE;
        List<PrivateZones.Zone> zones = PrivateZones.getZones();
        if (index >= 0 && index < zones.size()) {
            presentFragment(new PrivateZoneEditActivity(zones.get(index)));
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (listView != null) {
            listView.adapter.update(false);
        }
    }
}
