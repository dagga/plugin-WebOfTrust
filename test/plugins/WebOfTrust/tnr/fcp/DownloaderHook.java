/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.fcp;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;

import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.network.input.IdentityDownloader;
import plugins.WebOfTrust.network.input.IdentityDownloaderController;

/**
 * Interrupts transactions of WoT for tests, without changing WoT: Each import and each change of
 * trusts calls the {@link IdentityDownloader}s before it commits. This runs code of the test
 * before each such call. The last call is made when everything was stored already. */
public final class DownloaderHook {

	public interface Hook {
		/** May throw to make the transaction fail. */
		void beforeCall(String function);
	}

	private volatile Hook mHook = null;

	public DownloaderHook(WebOfTrust wot) throws Exception {
		Field field = IdentityDownloaderController.class.getDeclaredField("mDownloaders");
		field.setAccessible(true);
		IdentityDownloader[] downloaders
			= (IdentityDownloader[])field.get(wot.getIdentityDownloaderController());
		int last = downloaders.length - 1;
		IdentityDownloader original = downloaders[last];
		downloaders[last] = (IdentityDownloader)Proxy.newProxyInstance(
			IdentityDownloader.class.getClassLoader(),
			new Class<?>[] { IdentityDownloader.class },
			(proxy, method, arguments) -> {
				Hook hook = mHook;
				String function = method.getName();
				if(hook != null && (function.startsWith("store") || function.startsWith("on")))
					hook.beforeCall(function);
				try {
					return method.invoke(original, arguments);
				} catch(InvocationTargetException e) {
					throw e.getCause();
				}
			});
	}

	/** @param hook Null to call nothing anymore. */
	public void set(Hook hook) {
		mHook = hook;
	}

}
