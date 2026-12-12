"""Small policy-rule oracle controls; no Android routing is mocked as actual proof."""
import unittest
from receipt_checks import vpn_uid_ranges


class PolicyRulesTest(unittest.TestCase):
    def rules(self, priority=12000, prefix=''):
        return (f'{priority}: from all fwmark 0x0/0x20000 iif lo uidrange 0-10076 lookup 1009\n'
                f'{priority}: from all fwmark 0x0/0x20000 iif lo uidrange 10078-99999 lookup 1009\n'
                f'17000: from all {prefix}oif tun0 uidrange 0-10076 lookup 1009\n'
                f'17000: from all {prefix}oif tun0 uidrange 10078-99999 lookup 1009\n')

    def test_priority_and_optional_loopback_are_not_identity(self):
        for priority, prefix in [(12000, ''), (13000, 'iif lo '), (999, '')]:
            self.assertEqual([(0, 10076), (10078, 99999)], vpn_uid_ranges(self.rules(priority, prefix)))

    def test_wrong_table_range_or_interface_cannot_prove_uid_capture(self):
        rules = self.rules()
        for bad in [rules.replace('oif tun0', 'oif wlan0'),
                    rules.replace('oif tun0 uidrange 0-10076 lookup 1009', 'oif tun0 uidrange 0-10076 lookup 1010'),
                    rules.replace('oif tun0 uidrange 0-10076', 'oif tun0 uidrange 0-10077'),
                    rules.replace('0x0/0x20000', '0x0/0x10000'),
                    rules.replace('oif tun0 uidrange 0-10076', 'oif tun1 uidrange 0-10076')]:
            with self.assertRaises(AssertionError):
                vpn_uid_ranges(bad)


if __name__ == '__main__':
    unittest.main()
