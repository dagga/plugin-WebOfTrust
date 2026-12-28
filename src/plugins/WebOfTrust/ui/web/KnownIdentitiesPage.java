/* This code is part of WoT, a plugin for Freenet. It is distributed 
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.ui.web;

import java.util.Date;
import java.util.TreeMap;

import plugins.WebOfTrust.Identity;
import plugins.WebOfTrust.Identity.IdentityID;
import plugins.WebOfTrust.IdentityFetcher;
import plugins.WebOfTrust.OwnIdentity;
import plugins.WebOfTrust.Score;
import plugins.WebOfTrust.Trust;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.WebOfTrustQueries;
import plugins.WebOfTrust.exceptions.DuplicateTrustException;
import plugins.WebOfTrust.exceptions.InvalidParameterException;
import plugins.WebOfTrust.exceptions.NotInTrustTreeException;
import plugins.WebOfTrust.exceptions.NotTrustedException;
import plugins.WebOfTrust.exceptions.UnknownIdentityException;
import plugins.WebOfTrust.network.input.EditionHint;
import plugins.WebOfTrust.network.input.IdentityDownloaderSlow;
import plugins.WebOfTrust.database.ObjectSet;

import freenet.clients.http.InfoboxNode;
import freenet.clients.http.RedirectException;
import freenet.clients.http.SessionManager.Session;
import freenet.clients.http.ToadletContext;
import freenet.keys.FreenetURI;
import plugins.WebOfTrust.util.CurrentTimeUTC;
import freenet.support.HTMLNode;
import freenet.support.api.HTTPRequest;


/**
 * The page where users can manage others identities.
 * 
 * @author xor (xor@freenetproject.org)
 * @author Julien Cornuwel (batosai@freenetproject.org)
 */
public class KnownIdentitiesPage extends WebPageImpl {
	
	public static final int IDENTITIES_PER_PAGE = 15;
	
	private static enum SortBy {
	    Edition,
		Nickname,
		Score,
		LocalTrust
	};
	
	/**
	 * Creates a new KnownIdentitiesPage
	 * 
	 * @param toadlet A reference to the {@link WebInterfaceToadlet} which created the page, used to get resources the page needs.
	 * @param myRequest The request sent by the user.
	 * @throws RedirectException If the {@link Session} has expired. 
	 * @throws UnknownIdentityException If the owner of the {@link Session} does not exist anymore.
	 */
	public KnownIdentitiesPage(WebInterfaceToadlet toadlet, HTTPRequest myRequest, ToadletContext context) throws RedirectException, UnknownIdentityException {
		super(toadlet, myRequest, context, true);
	}

	@Override
	public void make(final boolean mayWrite) {
		if(mLoggedInOwnIdentity.isRestoreInProgress()) {
			makeRestoreInProgressWarning();
			return;
		}
		
		final boolean addIdentity = mRequest.isPartSet("AddIdentity");
		
		if(mayWrite && addIdentity) {
			try {
				mWebOfTrust.addIdentity(mRequest.getPartAsStringFailsafe("IdentityURI", 1024));
				HTMLNode successBox = addContentBox(l10n().getString("KnownIdentitiesPage.AddIdentity.Success.Header"));
				successBox.addChild("#", l10n().getString("KnownIdentitiesPage.AddIdentity.Success.Text"));
			}
			catch(Exception e) {
				addErrorBox(l10n().getString("KnownIdentitiesPage.AddIdentity.Failed"), e);
			}
		}
		
		if(mayWrite && mRequest.isPartSet("SetTrust")) {
			for(String part : mRequest.getParts()) {
				if(!part.startsWith("SetTrustOf"))
					continue;

				final String trusteeID;
				final String value;
				final String comment;

				try { 
					if(addIdentity) { // Add a single identity and set its trust value
						trusteeID = IdentityID.constructAndValidateFromURI(new FreenetURI(mRequest.getPartAsStringFailsafe("IdentityURI", 1024))).toString();
						value = mRequest.getPartAsStringFailsafe("Value", 4).trim();
						comment = mRequest.getPartAsStringFailsafe("Comment", Trust.MAX_TRUST_COMMENT_LENGTH + 1);				 	
					} else { // Change multiple trust values via the known-identities-list
						trusteeID = mRequest.getPartAsStringFailsafe(part, 128);
						value = mRequest.getPartAsStringFailsafe("Value" + trusteeID, 4).trim();
						comment = mRequest.getPartAsStringFailsafe("Comment" + trusteeID, Trust.MAX_TRUST_COMMENT_LENGTH + 1);
					}

					if(value.equals(""))
						mWebOfTrust.removeTrust(mLoggedInOwnIdentity.getID(), trusteeID);
					else {
						mWebOfTrust.setTrust(mLoggedInOwnIdentity.getID(), trusteeID,
						                     Byte.parseByte(value), comment);
					}
					
					if(addIdentity && (value.equals("") || Byte.parseByte(value) < 0)) {
						addErrorBox(l10n().getString("KnownIdentitiesPage.AddIdentity.NoTrustWarning.Header"), 
								l10n().getString("KnownIdentitiesPage.AddIdentity.NoTrustWarning.Text"));
					}
				} catch(NumberFormatException e) {
					addErrorBox(l10n().getString("KnownIdentitiesPage.SetTrust.Failed"), l10n().getString("Trust.InvalidValue"));
				} catch(InvalidParameterException e) {
					addErrorBox(l10n().getString("KnownIdentitiesPage.SetTrust.Failed"), e.getMessage());
				} catch(Exception e) {
					addErrorBox(l10n().getString("KnownIdentitiesPage.SetTrust.Failed"), e);
				}
			}
		}

		
		makeKnownIdentitiesList();
		makeAddIdentityForm(); // Put this after makeKnownIdentitiesList() so clicking through pages of the known identities list doesn't involve scrolling.
	}
	
	/**
	 * Makes a form where the user can enter the requestURI of an Identity he knows.
	 */
	private void makeAddIdentityForm() {
		
		// TODO Add trust value and comment fields and make them mandatory
		// The user should only add an identity he trusts
		HTMLNode addBoxContent = addContentBox(l10n().getString("KnownIdentitiesPage.AddIdentity.Header"));
	
		HTMLNode createForm = pr.addFormChild(addBoxContent, uri.toString(), "AddIdentity");

		createForm.addChild("span", new String[] {"title", "style"}, 
				new String[] { 
		            l10n().getString("KnownIdentitiesPage.AddIdentity.IdentityURI.Tooltip"), 
		            "border-bottom: 1px dotted; cursor: help;"} , 
		            l10n().getString("KnownIdentitiesPage.AddIdentity.IdentityURI") + ": ");
		
		createForm.addChild("input", new String[] {"type", "name", "size"}, new String[] {"text", "IdentityURI", "70"});
		createForm.addChild("br");
		
		
		createForm.addChild("input", new String[] { "type", "name", "value" }, new String[] { "hidden", "SetTrust", "true"});
		createForm.addChild("input", new String[] { "type", "name", "value" }, new String[] { "hidden", "SetTrustOf", "void"});

		createForm.addChild("span", l10n().getString("KnownIdentitiesPage.AddIdentity.Trust") + ": ")
		.addChild("input", new String[] { "type", "name", "size", "value" }, new String[] { "text", "Value", "4", "" });

		createForm.addChild("span", " " + l10n().getString("KnownIdentitiesPage.AddIdentity.Comment") + ": ")
		.addChild("input", new String[] { "type", "name", "size", "value" }, new String[] { "text", "Comment", "20", "" });

		createForm.addChild("br");
		
		
		createForm.addChild("input", new String[] { "type", "name", "value" }, new String[] { "submit", "AddIdentity", l10n().getString("KnownIdentitiesPage.AddIdentity.AddButton") });
	}
	
	private void makeRestoreInProgressWarning() {
		addErrorBox(l10n().getString("KnownIdentitiesPage.RestoreInProgressWarning.Header"), l10n().getString("KnownIdentitiesPage.RestoreInProgressWarning.Text"));
	}
	
	/**
	 * Get a xHTML color (#abcdef) corresponding to a trust level.
	 * Red : -100 or below
	 * Green : 100 or above
	 * Yellow : 0
	 * And all the intermediate colors between.
	 *
	 * @param trustLevel Level of trust
	 * @return Color (format #abcdef)
	 */
	public static String getTrustColor(int trustLevel) {
		final int r;
		final int g;

		if(trustLevel < 0) {
			r = 0xff;
			g = Math.max(0xff + (int)((trustLevel)*2.55f), 0x00);
		} else {
			g = 0xff;
			r = Math.max(0xff - (int)((trustLevel)*2.55f), 0x00);
		}

		String sR = Integer.toHexString(r);
		if(sR.length() == 1) {
			sR = "0" + sR;
		}
		String sG = Integer.toHexString(g);
		if(sG.length() == 1) {
			sG = "0" + sG;
		}

		return "#" + sR + sG + "00";
	}
	
	/**
	 * Makes the list of Identities known by the tree owner.
	 */
	private void makeKnownIdentitiesList() {

		final String nickFilter = mRequest.getPartAsStringFailsafe("nickfilter", 100).trim();
		String sortBy = mRequest.isPartSet("sortby") ? mRequest.getPartAsStringFailsafe("sortby", 100).trim() : "Nickname";
		String sortType = mRequest.isPartSet("sorttype") ? mRequest.getPartAsStringFailsafe("sorttype", 100).trim() : "Ascending";
		
		int page = mRequest.isPartSet("page") ? Integer.parseInt(mRequest.getPartAsStringFailsafe("page", Integer.toString(Integer.MAX_VALUE).length())) : 0;
		page = page - 1; // What we get passed is the user-friendly page number counting from 1, not 0.
		page = Math.max(0, page); // In case no page part was set, it would be -1
		
		final HTMLNode knownIdentitiesBox = pr.addFormChild(
			addContentBox(l10n().getString("KnownIdentitiesPage.KnownIdentities.Header")),
			 uri.toString(), "Filters").addChild("p");
		knownIdentitiesBox.addChild("input",
		                            new String[] { "type",   "name", "value" },
		                            new String[] { "hidden", "page", Integer.toString(page + 1)});
		
		
		InfoboxNode filtersBoxNode = getContentBox(l10n().getString("KnownIdentitiesPage.FiltersAndSorting.Header"));
		
		{ // Filters box
		knownIdentitiesBox.addChild(filtersBoxNode.outer);
		HTMLNode filtersBox = filtersBoxNode.content;
		filtersBox.addChild("#", l10n().getString("KnownIdentitiesPage.FiltersAndSorting.ShowOnlyNicksContaining") + " : ");
		filtersBox.addChild("input", new String[] {"type", "size", "name", "value"}, new String[]{"text", "15", "nickfilter", nickFilter});
		
		filtersBox.addChild("#", " " + l10n().getString("KnownIdentitiesPage.FiltersAndSorting.SortIdentitiesBy") + " : ");
		HTMLNode option = filtersBox.addChild("select", new String[]{"name", "id"}, new String[]{"sortby", "sortby"});
		TreeMap<String, String> options = new TreeMap<String, String>();
        options.put(SortBy.Edition.toString(), l10n().getString("KnownIdentitiesPage.FiltersAndSorting.SortIdentitiesBy.Edition"));
		options.put(SortBy.Nickname.toString(), l10n().getString("KnownIdentitiesPage.FiltersAndSorting.SortIdentitiesBy.Nickname"));
		options.put(SortBy.Score.toString(), l10n().getString("KnownIdentitiesPage.FiltersAndSorting.SortIdentitiesBy.Score"));
		options.put(SortBy.LocalTrust.toString(), l10n().getString("KnownIdentitiesPage.FiltersAndSorting.SortIdentitiesBy.LocalTrust"));
		for(String e : options.keySet()) {
			HTMLNode newOption = option.addChild("option", "value", e, options.get(e));
			if(e.equals(sortBy)) {
				newOption.addAttribute("selected", "selected");
			}
		}

		option =  filtersBox.addChild("select", new String[]{"name", "id"}, new String[]{"sorttype", "sorttype"});
		options = new TreeMap<String, String>();
		options.put("Ascending", l10n().getString("KnownIdentitiesPage.FiltersAndSorting.SortIdentitiesBy.Ascending"));
		options.put("Descending", l10n().getString("KnownIdentitiesPage.FiltersAndSorting.SortIdentitiesBy.Descending"));
		for(String e : options.keySet()) {
			HTMLNode newOption = option.addChild("option", "value", e, options.get(e));
			if(e.equals(sortType)) {
				newOption.addAttribute("selected", "selected");
			}
		}

		filtersBox.addChild("input", new String[]{"type", "value"}, new String[]{"submit", l10n().getString("KnownIdentitiesPage.FiltersAndSorting.SortIdentitiesBy.SubmitButton")});
		}

		// Display the list of known identities
		final HTMLNode identitiesTable = knownIdentitiesBox.addChild("table", "border", "0");
		identitiesTable.addChild(getKnownIdentitiesListTableHeader());
		
		WebOfTrustQueries.SortOrder sortInstruction
			= WebOfTrustQueries.SortOrder.valueOf("By" + sortBy + sortType);
		
		final int requestedPage = page;
		mWebOfTrust.readMuch(wot -> {
			makeKnownIdentitiesTable(wot, knownIdentitiesBox, identitiesTable, nickFilter,
				sortInstruction, requestedPage);
			return null;
		});
	}

	/** Adds the rows of the given page to the table, and the links to other pages below of it. */
	private void makeKnownIdentitiesTable(final WebOfTrustQueries wot,
			final HTMLNode knownIdentitiesBox, final HTMLNode identitiesTable,
			final String nickFilter, final WebOfTrustQueries.SortOrder sortInstruction, int page) {

		synchronized(wot) {
		long currentTime = CurrentTimeUTC.getInMillis();
		
		// Re-query it instead of using mLoggedInOwnIdentity because mLoggedInOwnIdentity is a
		// clone() and thus will not work with database queries on the WebOfTrust.
		// TODO: Performance: This can be removed once the TODO at
		// WebPageImpl.getLoggedInOwnIdentityFromHTTPSession() of not cloning the
		// OwnIdentity has been been resolved.
		final OwnIdentity ownId;
		try {
		    ownId = wot.getOwnIdentityByID(mLoggedInOwnIdentity.getID());
		} catch(UnknownIdentityException e) {
		    new ErrorPage(mToadlet, mRequest, mContext, e).addToPage(this);
		    return;
		}
		
		final ObjectSet<Identity> allIdentities
		    = wot.getAllIdentitiesFilteredAndSorted(ownId, nickFilter, sortInstruction);
		
		page = getExistingPage(page, allIdentities.size());
		final int indexOfFirstIdentity = page * IDENTITIES_PER_PAGE;
		final int end = Math.min(indexOfFirstIdentity + IDENTITIES_PER_PAGE, allIdentities.size());
		for(int i = indexOfFirstIdentity; i < end; ++i) {
			final Identity id = allIdentities.get(i);
			
			if(id == ownId) continue;

			HTMLNode row=identitiesTable.addChild("tr");
			
			// Nickname
			// FIXME: Code quality: Check whether HTML allows us to apply the title/style attributes
			// to the <a> returned by getLinkWithNickname() so this also works for other users of it
			// which don't want to embed the <a> in a <td>.
			row.addChild("td", new String[] {"title", "style"},
			                   new String[] {id.getRequestURI().toString(), "cursor: help;"})
			   .addChild(IdentityPage.getLinkWithNickname(mWebInterface, id));
			
			// Added date
			row.addChild("td", CommonWebUtils.formatTimeDelta(currentTime - id.getAddedDate().getTime(), l10n()));
			
			// Last fetched date
			Date lastFetched = id.getLastFetchedDate();
			if(!lastFetched.equals(new Date(0)))
				row.addChild("td", CommonWebUtils.formatTimeDelta(currentTime - lastFetched.getTime(), l10n()));
			else
				row.addChild("td", l10n().getString("Common.Never"));
			
			// Publish TrustList
			row.addChild("td", new String[] { "align" }, new String[] { "center" } , id.doesPublishTrustList() ? l10n().getString("Common.Yes") : l10n().getString("Common.No"));
			
			//Score
			try {
				final Score score = wot.getScore(ownId, id);
				final int scoreValue = score.getScore();
				final int rank = score.getRank();
				
				row.addChild("td", new String[] { "align", "style" }, new String[] { "center", "background-color:" + KnownIdentitiesPage.getTrustColor(scoreValue) + ";" } ,
						Integer.toString(scoreValue) +" ("+
						(rank != Integer.MAX_VALUE ?  rank : l10n().getString("KnownIdentitiesPage.KnownIdentities.Table.InfiniteRank"))
						+")");
			}
			catch (NotInTrustTreeException e) {
				// This only happen with identities added manually by the user
				row.addChild("td", l10n().getString("KnownIdentitiesPage.KnownIdentities.Table.NoScore"));	
			}
			
			// Own Trust
			row.addChild(getReceivedTrustCell(wot, ownId, id));
			
			// Checkbox
			row.addChild(getSetTrustCell(id));
			
			// Nb Trusters
			// TODO: Do a direct link to the received-trusts part of the linked page
			HTMLNode trustersCell = row.addChild("td", new String[] { "align" }, new String[] { "center" });
			trustersCell.addChild(new HTMLNode("a", "href", IdentityPage.getURI(mWebInterface, id.getID()).toString(),
					Long.toString(wot.getReceivedTrusts(id).size())));
			
			// Nb Trustees
			// TODO: Do a direct link to the given-trusts part of the linked page
			HTMLNode trusteesCell = row.addChild("td", new String[] { "align" }, new String[] { "center" });
			trusteesCell.addChild(new HTMLNode("a", "href", IdentityPage.getURI(mWebInterface, id.getID()).toString(),
					Long.toString(wot.getGivenTrusts(id).size())));
			
			// TODO: Show in advanced mode only once someone finally fixes the "Switch to advanced mode" link on FProxy to work on ALL pages.
			
			long edition = id.getLastFetchedEdition();
			String editionString = (edition != -1) ? Long.toString(edition) : "";
			row.addChild("td", "align", "center", editionString);
			
			// If no newer edition is announced then show the downloaded one, so the column shows
			// the newest edition known to exist. Hints are deleted once their edition is fetched,
			// so a pending hint is always above the downloaded edition.
			long editionHint = Math.max(getEditionHint(wot, id), edition);
			row.addChild("td", "align", "center",
				editionHint >= 0 ? Long.toString(editionHint) : "");
	    }
        identitiesTable.addChild(getKnownIdentitiesListTableHeader());
        knownIdentitiesBox.addChild(getKnownIdentitiesListPageLinks(page, allIdentities.size()));
        }
	}
	
	/**
	 * Returns the newest edition of the given {@link Identity} which the trust lists of its
	 * trusters announce and which was not downloaded yet, or -1 if there is none, for example
	 * because the Identity is up to date.
	 * 
	 * The {@link IdentityDownloaderSlow} keeps these {@link EditionHint}s. The legacy
	 * {@link Identity#getLatestEditionHint()} is only updated by the legacy
	 * {@link IdentityFetcher} anymore, so it is only used if that is enabled.
	 * 
	 * You must synchronize upon the given WebOfTrustQueries when using this. */
	private long getEditionHint(WebOfTrustQueries wot, Identity identity) {
		IdentityDownloaderSlow slow
			= mWebOfTrust.getIdentityDownloaderController().getIdentityDownloaderSlow();
		
		if(slow == null) // IdentityDownloaderController.USE_LEGACY_REFERENCE_IMPLEMENTATION
			return identity.getLatestEditionHint();
		
		return slow.getHighestEditionHint(wot, identity);
	}

	private HTMLNode getKnownIdentitiesListTableHeader() {
		HTMLNode row = new HTMLNode("tr");
		row.addChild("th", l10n().getString("KnownIdentitiesPage.KnownIdentities.TableHeader.Nickname"));
		row.addChild("th", l10n().getString("KnownIdentitiesPage.KnownIdentities.TableHeader.Added"));
		row.addChild("th", l10n().getString("KnownIdentitiesPage.KnownIdentities.TableHeader.Fetched"));
		row.addChild("th", l10n().getString("KnownIdentitiesPage.KnownIdentities.TableHeader.PublishesTrustlist"));
		row.addChild("th", l10n().getString("KnownIdentitiesPage.KnownIdentities.TableHeader.ScoreAndRank"));
		row.addChild("th", l10n().getString("KnownIdentitiesPage.KnownIdentities.TableHeader.TrustAndComment"));
		row.addChild("th").addChild(new HTMLNode("input", new String[] { "type", "name", "value" }, new String[] { "submit", "SetTrust", l10n().getString("KnownIdentitiesPage.KnownIdentities.Table.UpdateTrustButton") }));
		row.addChild("th", l10n().getString("KnownIdentitiesPage.KnownIdentities.TableHeader.Trusters"));
		row.addChild("th", l10n().getString("KnownIdentitiesPage.KnownIdentities.TableHeader.Trustees"));
		row.addChild("th", l10n().getString("KnownIdentitiesPage.KnownIdentities.TableHeader.Edition"));
		row.addChild("th", l10n().getString("KnownIdentitiesPage.KnownIdentities.TableHeader.EditionHint"));
		
		return row;
	}
	
	/**
	 * Gets a list of links to the pages of the known identities list. Will look like this:
	 * 1 to 5... currentPage-5 to currentPage+5 ... lastPage-5 to lastPage
	 * 
	 * @param currentPage The currently displayed page, counting from 0.
	 * @param identityCount Total amount of identities in the result set. This is used to compute the page count. TODO: Optimization: When using lazy database
	 *                      query evaluation, the amount of identities will not be computed until we have processed the whole database query. So the 
	 *                      computation of this parameter is expensive then and we should get rid of it. The link to the last page should be "Last" instead of
	 *                      a numeric label then. Bugtracker entry: https://bugs.freenetproject.org/view.php?id=6245
	 */
	private HTMLNode getKnownIdentitiesListPageLinks(final int currentPage, final int identityCount) {
	    final int pageCount = getPageCount(identityCount);
		final int lastPage = pageCount-1;
		
		HTMLNode div = new HTMLNode("div");
		
		if(pageCount == 1)
			return div;
		
		int lastDisplayedLink = -1;
		
		// Display links to first 5 pages excluding the current page.
		for(int i = 0; i < currentPage; ) {
			div.addChild(getSingleKnownIdentitiesListPageLink(currentPage, i));
			lastDisplayedLink = i;
			
			++i; 
			
			if(i >= 5) { // Display 5 links at most
				if(i < currentPage-5) // The next loop displays links starting from currentPage-5. If our next link wouldn't fall into that range, add dots.
					div.addChild("#", "...");
				break;
			}
		}
		
		// Display 5 links before and after current page, excluding last page.
		for(int i = Math.max(currentPage-5, lastDisplayedLink+1); i < lastPage; ) {
			div.addChild(getSingleKnownIdentitiesListPageLink(currentPage, i));
			lastDisplayedLink = i;
			
			++i;
			
			if(i > currentPage+5) {
				if(i != lastPage) // If the next link would not have been the lastPage, add "..." for the missing pages in between
					div.addChild("#", "...");
				break;
			}
		}
		
		// Display last page
		if(lastDisplayedLink != lastPage)
			div.addChild(getSingleKnownIdentitiesListPageLink(currentPage, lastPage));

		return div;
	}
	
	/** @return Count of pages we would paginate into for the given total amount of identities. */
    static int getPageCount(final int identityCount) {
       int result = identityCount / IDENTITIES_PER_PAGE;
       result    += ((identityCount % IDENTITIES_PER_PAGE > 0) ? 1 : 0);
       result     = (result == 0 ? 1 : result);
       return result;
    }

	/**
	 * The user can supply a higher page index than there are pages. This can happen when the user
	 * changes the search filters while not being on the first page.
	 *
	 * @param page The index of a page, 0 is the first one.
	 * @return The same index if it exists, otherwise the one of the last page. The page after a
	 *     completely filled last one is accepted, too, it is empty. */
	static int getExistingPage(final int page, final int identityCount) {
		// long because the user can supply any int.
		final long indexOfFirstIdentity = (long)page * IDENTITIES_PER_PAGE;
		return indexOfFirstIdentity <= identityCount ? page : getPageCount(identityCount) - 1;
	}
    
	/**
	 * Get a single entry in the link list to the pages of the known identities list.
	 * 
	 * TODO: This currently returns a button, not an actual link. We need a button instead of a link because it must submit the "Filters" form. Use CSS
	 *       or Javascript to make it look like a link to follow the style convention of having the page list being links, not buttons.
	 * 
	 * @param currentPage The currently displayed page, counting from 0. Used to decide whether the link should really be a link or just a bold number,
	 *                    which indicates which page the user is on
	 * @param desiredPage The page to which the link shall point.
	 */
	private HTMLNode getSingleKnownIdentitiesListPageLink(final int currentPage, int desiredPage) {
		final String desiredPageString = Integer.toString(desiredPage + 1);
		
		if(currentPage != desiredPage)
			return new HTMLNode("input", new String[]{ "type", "name", "value" },
			                             new String[]{ "submit", "page", desiredPageString });
		else
			return new HTMLNode("b", desiredPageString);
	}
	
	private HTMLNode getReceivedTrustCell(WebOfTrustQueries wot, OwnIdentity truster, Identity trustee) throws DuplicateTrustException {

		String trustValue = "";
		String trustComment = "";
		Trust trust;
		
		try {
			trust = wot.getTrust(truster, trustee);
			trustValue = String.valueOf(trust.getValue());
			trustComment = trust.getComment();
		}
		catch (NotTrustedException e) {
		} 
			
		HTMLNode cell = new HTMLNode("td");
		if(trustValue.length()>0) {
			cell.addAttribute("style", "background-color:" + KnownIdentitiesPage.getTrustColor(Integer.parseInt(trustValue)) + ";");
		}

		
		// Trust value input field
		cell.addChild("input", new String[] { "type", "name", "size", "maxlength", "value" }, 
				new String[] { "text", "Value" + trustee.getID(), "4", "4", trustValue });
		
		// Trust comment input field
		cell.addChild("input", new String[] { "type", "name", "size", "maxlength", "value" }, 
				new String[] { "text", "Comment" + trustee.getID(), "50", Integer.toString(Trust.MAX_TRUST_COMMENT_LENGTH), trustComment });

		return cell;
	}
	
	private HTMLNode getSetTrustCell(Identity trustee) {
		HTMLNode cell = new HTMLNode("td");
		// There can be multiple checkboxes with the same name in HTML, however Fred does not support it...
		cell.addChild(new HTMLNode("input", new String[] { "type", "name", "value" }, new String[] { "checkbox", "SetTrustOf" + trustee.getID(), trustee.getID()}));
		return cell;
	}
}
