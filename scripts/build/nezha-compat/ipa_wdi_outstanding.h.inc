/* nezha build compat (NOT from Xiaomi/Qualcomm): the dataipa headers available to this build
 * (Motorola MMI-V2VL35 tag) predate IPA_WDI3_PENDING_BUFF_REPORT. The wlan driver only reads the two
 * counters below. Struct layout and the exported symbol's CRC are UNVERIFIED against the device ipam. */
struct ipa_wdi_outstanding_buffs {
	u32 no_tx_outstanding_buffs;
	u32 no_rx_outstanding_buffs;
};
int ipa_wdi_get_outstanding_buffers(ipa_wdi_hdl_t hdl,
				    struct ipa_wdi_outstanding_buffs *out);

