/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr;

/**
 * Fixed SSK key pairs for the non-regression tests (TNR), so the IDs of the identities and thus
 * the golden files are stable. Taken from WoTTest and XMLTransformerTest.
 *
 * Identities with an insert URI can be OwnIdentitys, the others only remote identities. */
public final class Keys {

	private Keys() {}

	public static final String INSERT_O = "USK@ZTeIa1g4T3OYCdUFfHrFSlRnt5coeFFDCIZxWSb7abs,ZP4aASnyZax8nYOvCOlUebegsmbGQIXfVzw7iyOsXEc,AQECAAE/WebOfTrust/0";
	public static final String REQUEST_O = "USK@sdFxM0Z4zx4-gXhGwzXAVYvOUi6NRfdGbyJa797bNAg,ZP4aASnyZax8nYOvCOlUebegsmbGQIXfVzw7iyOsXEc,AQACAAE/WebOfTrust/0";

	public static final String INSERT_A = "USK@AJy2oHQ-W7wXVFmfYHY2igmC0SUEMgIetxL2HbNqaXT0,yz5HdAA36MBOlmumfEFukNPwP1vHjwiWGy-GCMTIuT8,AQECAAE/WebOfTrust/0";
	public static final String REQUEST_A = "USK@uKbou7HXlFrQWMIMxOqYqdVcgPpTAeSaJtoAHtBk~Tg,yz5HdAA36MBOlmumfEFukNPwP1vHjwiWGy-GCMTIuT8,AQACAAE/WebOfTrust/0";

	public static final String INSERT_B = "USK@Rcb3gXZXynQOJmDNqKMEht87sr3mtTYl9wsyblTpt0k,Ond06NVRidGaLrvpbi~gIo5eigsSebVWPHEto7lGPgA,AQECAAE/WebOfTrust/0";
	public static final String REQUEST_B = "USK@9SWa5sYwQm2O738SPLva0wpHd7KECrOe8iQdts8auXI,Ond06NVRidGaLrvpbi~gIo5eigsSebVWPHEto7lGPgA,AQACAAE/WebOfTrust/0";

	public static final String INSERT_E = "SSK@egaZBiTrPGsiLVBJGT91MOX5jtC6pFIDFDyjt3FcsRI,GDQlSg9ncBBF8XIS-cXYb-LM9JxE3OiSydyOaZgCS4k,AQECAAE/";
	public static final String REQUEST_E = "SSK@lY~N0Nk5NQpt6brGgtckFHPY11GzgkDn4VDszL6fwPg,GDQlSg9ncBBF8XIS-cXYb-LM9JxE3OiSydyOaZgCS4k,AQACAAE/";

	public static final String REQUEST_S = "USK@hAOgofNsQEbT~aRqGuXwt8vI7tOeQVCrcIHrD9PvS6g,fG7LHRJhczCAApOwgaXNJO41L8wRIZj9oN37LSLZZY8,AQACAAE/WoT/0";
	public static final String REQUEST_C = "USK@qd-hk0vHYg7YvK2BQsJMcUD5QSF0tDkgnnF6lnWUH0g,xTFOV9ddCQQk6vQ6G~jfL6IzRUgmfMcZJ6nuySu~NUc,AQACAAE/WoT/0";
	public static final String REQUEST_M1 = "USK@XoOIYo6blZDb6qb2iaBKJVMSehnvxVnxkgFCtbT4yw4,92NJVhKYBK3B4oJkcSmDaau53vbzPMKxws9dC~fagFU,AQACAAE/WoT/0";
	public static final String REQUEST_M2 = "USK@rhiNEDWcDXNvkT7R3K1zkr2FgMjW~6DudrAbuYbaY-w,Xl4nOxOzRyzHpEQwu--nb3PaLFSK2Ym9c~Un0rIdne4,AQACAAE/WoT/0";
	public static final String REQUEST_M3 = "USK@9c57T1yNOi7aeK-6lorACBcOH4cC-vgZ6Ky~-f9mcUI,anOcB7Z05g55oViCa3LcClrXNcQcmR3SBooN4qssuPs,AQACAAE/WoT/0";

}
