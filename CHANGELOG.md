# Changelog

What each release changed for you, newest first. Each line is a commit's summary, linked to its full description and diff. Releases before 2.1.1 are described by their release commits.

## 4.1.0 - 2027-01-01

### Breaking changes

- Read an AS number above 2^31 in a prefix's other_origins, so `getOtherOrigins()` is a `List<Long>` where it was a `List<Integer>` ([`7fc92bf`](https://github.com/internetdata/sdk-java/commit/7fc92bf98790845f30f0ba69c721ec6b70f287d7))

### Features

- Send a visitor's user agent with a lookup or a batch ([`e9df8d6`](https://github.com/internetdata/sdk-java/commit/e9df8d6c73450c41a729562bc790884561398dc9))
- Middleware: let a verified crawler through with allowBots ([`55cd8c2`](https://github.com/internetdata/sdk-java/commit/55cd8c2ecdd676c9c68fdf65ccab7c9e3b7784b0))
- Add reverse_ip, reverse_asn, reverse_ns, reverse_mx and a domain's company; deprecate hosted_domains and cohosted_domains ([`f16dcf3`](https://github.com/internetdata/sdk-java/commit/f16dcf37aba433e3cae2ec256ec7ff550dae1dad))
- Read whether an address is an ISP proxy: isIspproxy and ispproxy ([`9752a25`](https://github.com/internetdata/sdk-java/commit/9752a25f285d63dd5f8c30432d17fa608f9a1da2))
- Read the domains an organization's IP ranges are listed under: ip_ranges.domains and a range's domain ([`1b47011`](https://github.com/internetdata/sdk-java/commit/1b47011f26893a984a407d606d268d22d4a813ec))
- Read whether an address is in IP Place: isPlace and place ([`a2fb927`](https://github.com/internetdata/sdk-java/commit/a2fb9275e23e71a35f6e93f67af5521f73a7a475))
- Middleware: a failed lookup and a missing key are logged ([`d075378`](https://github.com/internetdata/sdk-java/commit/d0753788108047461d902618a19fa3e0c6ae4961))
- Spec 2026.12.25: a place's region, and what its coordinates point at ([`cf753e6`](https://github.com/internetdata/sdk-java/commit/cf753e6744c96e346e2506c58518bd783ac60ec3))
- Spec 2026.12.27.2: how a residential or mobile proxy matched ([`21f5c76`](https://github.com/internetdata/sdk-java/commit/21f5c769af824d88c3ef616f627d82e8df2af350))

### Fixes

- Middleware: allowBots sends the User-Agent of 36 more named crawlers ([`7aa9d16`](https://github.com/internetdata/sdk-java/commit/7aa9d169c3349bdf273eca1b552be3caee21564c))
- Middleware: allowBots sends the User-Agent of 5 more named crawlers ([`2b40498`](https://github.com/internetdata/sdk-java/commit/2b40498b9a9f88aba0904f67bb3ac25ff08c5b91))
- Five more crawler terms, and four more OAuth host test vectors ([`17cf821`](https://github.com/internetdata/sdk-java/commit/17cf82104a1acd8f17143625f28285c85e24d386))
- Nine more crawler terms, and drop an OAuth host test vector that names no valid host ([`fb63b42`](https://github.com/internetdata/sdk-java/commit/fb63b425d7f980c12ce7993ed278e3e1b2e54c19))
- Middleware: allowBots sends the User-Agent of 7 more named crawlers ([`4df1f9a`](https://github.com/internetdata/sdk-java/commit/4df1f9a45e799345b5f7833b9a93fd9b7cd85a81))
- Middleware: allowBots sends the User-Agent of 5 more named crawlers ([`dd54c7c`](https://github.com/internetdata/sdk-java/commit/dd54c7cc3b6c1ee39562c2517e667dbbd697f880))
- Middleware: allowBots sends the User-Agent of 2 more named crawlers ([`10fef34`](https://github.com/internetdata/sdk-java/commit/10fef3473666618fafa2ad9b4e7341e8e5c8ef85))
- Middleware: allowBots sends the User-Agent of 4 more named crawlers ([`89acc91`](https://github.com/internetdata/sdk-java/commit/89acc910be8fb7b9b596b2f9f986f19df458a152))
- Middleware: allowBots sends the User-Agent of 2 more named crawlers, and the corpus holds seven agents that are no crawler ([`f3fd5e3`](https://github.com/internetdata/sdk-java/commit/f3fd5e3b2937c7d8902471c3556bc912fab32067))
- Middleware: allowBots sends the User-Agent of 7 more named crawlers ([`db1d88e`](https://github.com/internetdata/sdk-java/commit/db1d88e241648d0da01fc8e057c2b2cf8b2b7338))
- Middleware: allowBots sends the User-Agent of 6 more named crawlers ([`292fa4e`](https://github.com/internetdata/sdk-java/commit/292fa4e0274095093639a8060a83b1f4b9e10da4))
- Middleware: allowBots sends the User-Agent of 6 more named crawlers ([`1b241aa`](https://github.com/internetdata/sdk-java/commit/1b241aa567a58eaa8d3cfa91ce5aa9240a774fb6))
- Middleware: allowBots sends the User-Agent of Klaviyo's crawler ([`1d4e8f2`](https://github.com/internetdata/sdk-java/commit/1d4e8f2af53548560b641bb92043ec5d9ca3d2f8))
- Middleware: allowBots sends the User-Agent of 14 more named crawlers ([`52b2449`](https://github.com/internetdata/sdk-java/commit/52b24490206770fcd1e274999005361542976dde))
- Middleware: allowBots sends the User-Agent of 8 more named crawlers ([`f997fa4`](https://github.com/internetdata/sdk-java/commit/f997fa4f6f15f9540787f3e3d4ad1e0f21534774))
- Middleware: say when a crawler's agent was withheld from the lookup ([`5331c5d`](https://github.com/internetdata/sdk-java/commit/5331c5da59ec9e0057d7a8b641a16ee721e4c5e8))
- Middleware: read four more crawlers' names ([`275d1c4`](https://github.com/internetdata/sdk-java/commit/275d1c4459b5646b4e6f60e3dd26b74a83d562be))
- Refuse a cache size or TTL no cache can keep where it is set ([`d825f93`](https://github.com/internetdata/sdk-java/commit/d825f93b591453b9f405d3f6d2d0210f1a1b4ba5))
- Read a download redirect with no usable Location as a retried server error ([`ce13dd0`](https://github.com/internetdata/sdk-java/commit/ce13dd09b241a706d65c06cde948069ccaa6e197))
- Middleware: log a spent quota (429 quota_exceeded) once a minute ([`3a6f8d7`](https://github.com/internetdata/sdk-java/commit/3a6f8d7cbb805859f97d4a9c8272751b44db21b6))
- Lookup: a string that is no IPv6 address is refused, not answered as one ([`22dfbcf`](https://github.com/internetdata/sdk-java/commit/22dfbcf6f1a77472f2c25ab7c1d83ec6f7de248f))
- Builder: a base URL that is no http or https URL is refused where it is set ([`ea61f41`](https://github.com/internetdata/sdk-java/commit/ea61f4126dfb4ef9215e8f79d3fddd4ec662abe4))
- Middleware: a link-local peer with its zone is a private address, not a failed lookup ([`da88b2f`](https://github.com/internetdata/sdk-java/commit/da88b2f981a6bc6def6b6df35cfe3a080ec2f982))
- Refuse an empty string where a number or a flag belongs ([`f031c53`](https://github.com/internetdata/sdk-java/commit/f031c530828371bfff136c955b1edf22e1e49857))
- Word a capped answer as the organization's quota being used up ([`a8fb1e7`](https://github.com/internetdata/sdk-java/commit/a8fb1e704dc174510f928a02da51a3ee6e156198))
- An empty error message falls back to the API's rc ([`ab796ff`](https://github.com/internetdata/sdk-java/commit/ab796ff93a14929624d0a4036451bc82047dd5be))
- Refuse an answer with anything after it but whitespace ([`403eb99`](https://github.com/internetdata/sdk-java/commit/403eb9916026aab710f61a887c9d23a9a3c734af))
- Raise Jackson to 2.23.1 ([`d9cff45`](https://github.com/internetdata/sdk-java/commit/d9cff4599a9cc3a88a16a089dd38758bf8dff91e))
- Middleware: a bound with a NaN limit is refused when the middleware is built ([`e776ce2`](https://github.com/internetdata/sdk-java/commit/e776ce29df7edf3d6cc6cbe4cc51a56460be82eb))
- Middleware: a bound written as a plain map is refused when built ([`aea32b5`](https://github.com/internetdata/sdk-java/commit/aea32b5cc33c6c89ae0d25c5be7b14e2d049d9dd))
- Spec 2026.12.22.2: a spent quota, and is_tor as any Tor node ([`bea90cf`](https://github.com/internetdata/sdk-java/commit/bea90cf191807f070914e4677fd96b51fee94d10))
- A zoned IPv6 address is judged without its zone ([`e1d0704`](https://github.com/internetdata/sdk-java/commit/e1d0704d213ccc505c97935ed9de674dd24c4163))
- Cache: one entry for every spelling of an IPv6 address ([`57c30c8`](https://github.com/internetdata/sdk-java/commit/57c30c8545b289b380b4d820e4668d9bf7290557))
- Middleware: warn of a non-public client address once, whatever the address ([`cb44dfe`](https://github.com/internetdata/sdk-java/commit/cb44dfe1c4a1df38fb01a2cefe1b28d0247408d6))
- Middleware: name a private peer in the warning without its zone ([`67eb51b`](https://github.com/internetdata/sdk-java/commit/67eb51b0afe8b7c74eecbde63d195d363520fca3))
- Middleware: allowBots remembers only a public address, under one text ([`061e034`](https://github.com/internetdata/sdk-java/commit/061e034652ed0cd957ab5dd4af71c13142b6234e))
- Middleware: allowBots sends at most the 1,024 bytes of a User-Agent the API reads ([`8756bea`](https://github.com/internetdata/sdk-java/commit/8756bea16aac07c4e9f7e393b432e730f8e2f369))
- A closed client says it is closed ([`03d5e8b`](https://github.com/internetdata/sdk-java/commit/03d5e8b101e4c06276d892b1e6b95d92abb34620))
- A batch the executor refuses no longer uses up a concurrency slot ([`587c977`](https://github.com/internetdata/sdk-java/commit/587c97754d4bbe14f6eab13d27d535a3d7d95206))
- A base URL that cannot be read keeps its login out of the error ([`138d075`](https://github.com/internetdata/sdk-java/commit/138d075edba2a29626e4ff8f1d2144337cf44ed9))
- Middleware: recognize seven more crawlers ([`086c7f2`](https://github.com/internetdata/sdk-java/commit/086c7f25907db745facca867cd416bb779a72878))
- Read every answer as UTF-8, whatever the program's default charset is ([`0ae4a48`](https://github.com/internetdata/sdk-java/commit/0ae4a48e046ba58408e4f63c9313d497eca343d6))
- lookup refuses an IPv4 leading zero, and its refusal no longer repeats the text ([`1d3543e`](https://github.com/internetdata/sdk-java/commit/1d3543e5139c964bf0eb89dc09fac4c3d4df65eb))
- lookupBatch sends an IPv4 leading zero rather than answering it as private ([`bf3fc28`](https://github.com/internetdata/sdk-java/commit/bf3fc2827670317003bd9721e1029a7c37569a6b))
- Refuse a lookup answer with any member sent as null but a place's coordinates ([`e3b7472`](https://github.com/internetdata/sdk-java/commit/e3b74725da6ca06ccdbd489ede5df310f983b9e3))
- Middleware: say at error level that the base URL is wrong when a lookup answers 404 ([`677786f`](https://github.com/internetdata/sdk-java/commit/677786ff543d5d79d49d962ff302ae3ab80310dd))
- Middleware: allowBots recognizes FeedBlitz, Inoreader, Feedbin and three more ([`de4e91b`](https://github.com/internetdata/sdk-java/commit/de4e91b71e9eb79941b8f9ad4486ff595b7f2402))
- A download link that cannot be fetched fails as server_error, and no error repeats it ([`3d82b4c`](https://github.com/internetdata/sdk-java/commit/3d82b4cbc56e98143d4c99b3f3c273b05a32f349))
- authorizationUrl leaves out a login in the base URL, and a port past 65535 is refused ([`daa1952`](https://github.com/internetdata/sdk-java/commit/daa19522eac9def80223ee1e7ce897ffaca17671))
- Middleware: a condition term no answer can match is refused when it is built ([`85aa17f`](https://github.com/internetdata/sdk-java/commit/85aa17fed8a7555c47b761618076f502b0f94b68))
- Middleware: a null timeout or condition is read as unset ([`f07ed18`](https://github.com/internetdata/sdk-java/commit/f07ed186e7413c2aa9fd7f16f456130a6d8ae36d))
- A change to a lookup's answer no longer reaches the next caller from the cache ([`1a3842b`](https://github.com/internetdata/sdk-java/commit/1a3842b043e053674a03aea754648fafd1ab512e))
- An answer that cannot be read carries the status it was served with ([`c376cb0`](https://github.com/internetdata/sdk-java/commit/c376cb0ea485e81f567fb694d6529797bf9dcd72))
- Middleware: recognize five more crawlers ([`b3d0817`](https://github.com/internetdata/sdk-java/commit/b3d08173eaaa05c2ff7629b03eb87062a27c0acf))
- Keep over-long batch lines from failing the addresses sent with them ([`71c652d`](https://github.com/internetdata/sdk-java/commit/71c652d9c9e0cea7b0bd2dbc3a786268e45418d5))
- Fail a download link that is no whole http(s) URL as a server error ([`c8d3818`](https://github.com/internetdata/sdk-java/commit/c8d3818ab1f806c68771e470502d941718bff8dd))
- Middleware: no lookup failure throws out of evaluate ([`8370cc2`](https://github.com/internetdata/sdk-java/commit/8370cc26545d6df82cf6303f7ef45889b4b37e1b))
- Middleware: recognize three more crawlers ([`ea4644e`](https://github.com/internetdata/sdk-java/commit/ea4644edad725654d2db31482ed7fa8fac50e3a4))
- Middleware: read a visitor's address written with its port ([`d65dac7`](https://github.com/internetdata/sdk-java/commit/d65dac7f7194aaeaf50ac7c8bcb3ec660e415678))
- Builder: refuse a base URL whose password holds a raw /, ? or # ([`7ce476d`](https://github.com/internetdata/sdk-java/commit/7ce476d48c61692810f6c87f6b4a7f324945edd2))
- Keep tokens, the device code and the API key out of printed answers ([`89511c6`](https://github.com/internetdata/sdk-java/commit/89511c680cbc92629ab7668578e3b53d791927bd))
- Batches: a line past 50,000 characters no longer fails its whole request ([`414bccf`](https://github.com/internetdata/sdk-java/commit/414bccf7c4ae278367abc1df2150e7facb5c43f2))
- Send a lone surrogate in a user agent as U+FFFD ([`64fe6a6`](https://github.com/internetdata/sdk-java/commit/64fe6a6e145b59fc3e2a4a93f13517ffc6ff5499))
- Batches: refuse a user agent too long for a request once, sending nothing ([`9139da4`](https://github.com/internetdata/sdk-java/commit/9139da43d8b281e6581f97626abcc9d7c5fa7ac2))
- isBogon: an IPv4 address with a leading zero is no address, so no bogon ([`cbcdf57`](https://github.com/internetdata/sdk-java/commit/cbcdf57d359f750958da0ad77859b0b557aedbe1))
- Builder: refuse every @ past the base URL's host ([`762d73c`](https://github.com/internetdata/sdk-java/commit/762d73ca77373ab615ebe5ab5639ff8706eb3db3))
- Lookup: refuse a "::" that stands for no group ([`64e814a`](https://github.com/internetdata/sdk-java/commit/64e814a5af46312fe5b716ef475d849393cba8ac))
- Middleware: report a plan gap in any alternative of a condition ([`d58cd98`](https://github.com/internetdata/sdk-java/commit/d58cd982eaa0137f81e67756332964d18d60afc0))
- Middleware: recognize more crawlers ([`38d581a`](https://github.com/internetdata/sdk-java/commit/38d581ac6f6fb3d72702fcdc8a56f7d2137752b0))
- Recognize eight more crawler signatures with allowBots ([`448a15b`](https://github.com/internetdata/sdk-java/commit/448a15bd3e85be6600a19f7256ede6005ccf8c1d))
- Handle an IPv4 address and port in the same brackets ([`2306f87`](https://github.com/internetdata/sdk-java/commit/2306f875d0b927233f2d2f999a26eff5565ff5a2))
- Refuse an empty block condition list at construction ([`7bbe599`](https://github.com/internetdata/sdk-java/commit/7bbe599706a7f30da8688af5891ab141621d984f))

## 4.0.0 - 2026-12-01

### Breaking changes

- Raise quota_exceeded for a capped answer, drop trialExpired, and read a left-out member as absent ([`0c38f04`](https://github.com/internetdata/sdk-java/commit/0c38f042e5fc1513ab7382d783e8a6f83473dee0))

### Features

- Middleware: fail open on a capped lookup, and say so once a minute ([`3609ab1`](https://github.com/internetdata/sdk-java/commit/3609ab1550e4215cd961811f9e2e342b4aed4246))

### Fixes

- Re-pin the spec to 2026.11.27, and drop the trial's UTC month from the Javadoc ([`db86eda`](https://github.com/internetdata/sdk-java/commit/db86eda65cf9cb4e45503de1a55142612e23af77))
- Spec 2026.11.29: the account endpoints take an OAuth token, members typed ([`ff050d3`](https://github.com/internetdata/sdk-java/commit/ff050d39739b38c85845946160a9490df411c9c1))

## 3.0.0 - 2026-11-26

### Breaking changes

- Read a tier, standing, license type, format or outcome the API adds ([`a66eaca`](https://github.com/internetdata/sdk-java/commit/a66eacafdea7d5c84d5ef09313a419100efffe48))
- Re-pin the spec to 2026.11.21: is_bot on every answer, and a paid answer's bot ([`16999ea`](https://github.com/internetdata/sdk-java/commit/16999ea4dcf3d984efae52ae5bd8665a3b591d79))

### Features

- Read a paid domain answer's hosting, co-hosted domains, home page, redirects and backlinks ([`24dbbec`](https://github.com/internetdata/sdk-java/commit/24dbbec2e92843060693d3fe558ba4d0bcf4153e))
- Match a block condition against a list member when any element matches ([`f6321af`](https://github.com/internetdata/sdk-java/commit/f6321afff266265223a1cc35c06c4921988ba072))
- Name the library in every request's User-Agent ([`5f8036b`](https://github.com/internetdata/sdk-java/commit/5f8036bff1b36840d1ea7333ef70ff1d10af3a56))

### Fixes

- Read a keyless answer without the bot, carrier, satellite and service flags ([`4ad26c1`](https://github.com/internetdata/sdk-java/commit/4ad26c104be859d9e83fff39b0ede8cdcb18af45))
- Re-pin the spec to 2026.11.23: refuse a seen day that is no date ([`0a04035`](https://github.com/internetdata/sdk-java/commit/0a0403504173d1b3444324f70c2b3cbb1b1cd90c))
- Cache a spent trial's or a reached cap's answer for a minute at most ([`7fa6ba7`](https://github.com/internetdata/sdk-java/commit/7fa6ba780b22bb392102a15012bdda16ba85cfb2))
- Re-pin the spec to 2026.11.17 as republished: KEY_OVER_HTTP on the account 403 ([`278bfa4`](https://github.com/internetdata/sdk-java/commit/278bfa48a4f518255dd52bb47aadb456ce900d6c))
- Re-pin the spec to 2026.11.20: the free trial without a count or period ([`d6cf5a2`](https://github.com/internetdata/sdk-java/commit/d6cf5a288803037fc47a56250e0f0c6aa9436cb1))
- Re-pin the spec to 2026.11.22 ([`025baf3`](https://github.com/internetdata/sdk-java/commit/025baf31c1c1567b3cb13d2fb56fe2439b917e9a))
- Re-pin the spec to 2026.11.25: a field is on a paid plan or the trial ([`278a770`](https://github.com/internetdata/sdk-java/commit/278a7700097abefd3b876afe5a7a822507924cb8))

## 2.10.0 - 2026-11-17

### Features

- Read cap_reached on a paid answer past its overage cap ([`2e28e38`](https://github.com/internetdata/sdk-java/commit/2e28e38c35662095ccb54d49a567c68f32f7a254))
- Read an AS's rank, neighbors and hosted domains, and the plan's name ([`98788d0`](https://github.com/internetdata/sdk-java/commit/98788d08b0fcea551b4d4fa8f761f5aaa8963935))
- Read hosted_domains' 10 most popular domains ([`b29d860`](https://github.com/internetdata/sdk-java/commit/b29d86028499a99c2b36230578480e2911a0b3da))

### Fixes

- Re-pin the spec to 2026.11.13 as republished: the ip.lookup scope 403 ([`3fefd49`](https://github.com/internetdata/sdk-java/commit/3fefd493628a5cb405bab2bc8a899a8881e32457))

## 2.9.0 - 2026-11-14

### Features

- Add the framework middleware core ([`dc9002a`](https://github.com/internetdata/sdk-java/commit/dc9002a53405e861dd821052d35ebca9de7fbe47))

## 2.8.0 - 2026-11-13

### Features

- Look up addresses, AS numbers and domains ([`ff3ba3f`](https://github.com/internetdata/sdk-java/commit/ff3ba3f1af12e770fe0838eedc2b86f02437d095))
- Default to https://api.internetdata.io, and sign in at its apex ([`6c350dc`](https://github.com/internetdata/sdk-java/commit/6c350dcffece44732ffc861be0d0ef24a7875c61))

### Fixes

- Re-pin the spec to 2026.11.13: the lookups ([`762f730`](https://github.com/internetdata/sdk-java/commit/762f730d2b22826d4ae05c30a42dde896578c339))

## 2.7.1 - 2026-11-09

### Fixes

- Re-pin the spec to 2026.11.08: the token and revoke descriptions ([`0fcca89`](https://github.com/internetdata/sdk-java/commit/0fcca893767f505e983793c0ebea99a1707f38cf))

## 2.7.0 - 2026-11-07

### Features

- Download a named build: downloadUrl, download and downloadBytes take a build ([`f028cb9`](https://github.com/internetdata/sdk-java/commit/f028cb9a1a5ead76bf0c353ab203c0335d6fab63))

### Fixes

- Re-pin the spec to 2026.11.05: the download's build parameter ([`3fb0533`](https://github.com/internetdata/sdk-java/commit/3fb0533eeef9f8e897450315aa4dc36107369ecb))

## 2.6.4 - 2026-11-07

### Fixes

- End the device poll at its deadline without asking again ([`782cf3b`](https://github.com/internetdata/sdk-java/commit/782cf3b65f50e6c6dfb764545092e527485d6235))

## 2.6.3 - 2026-11-03

### Fixes

- Re-pin the spec to 2026.11.02: ID and IDs in its descriptions ([`5c974ee`](https://github.com/internetdata/sdk-java/commit/5c974ee9ed352f7748c62994dad4e1035ede8e2b))
- Write ID and IDs in prose, never id or ids ([`41af5ee`](https://github.com/internetdata/sdk-java/commit/41af5ee116a1ab16ce9b39ff931226c2d1f0f891))

## 2.6.2 - 2026-10-26

### Fixes

- Refuse an API key holding a character outside ASCII ([`b284da1`](https://github.com/internetdata/sdk-java/commit/b284da13156b7fa3105ddd40e83967ed81f4ce2e))
- Read dates as RFC 3339 alone ([`9041e6c`](https://github.com/internetdata/sdk-java/commit/9041e6c9a39a0b68a1c2bcd180fd5371171e57b3))
- Refuse an answer holding a null, an unknown license type or a bad row ([`079fabf`](https://github.com/internetdata/sdk-java/commit/079fabf0dbeadb2052c7bd5c027ce6cf8bf85586))

## 2.6.1 - 2026-10-21

### Fixes

- Re-pin the spec to 2026.10.21: a 403 for a refused address ([`3ee56f7`](https://github.com/internetdata/sdk-java/commit/3ee56f785bdad07dc9cdcd7837e6a4834dbddee7))

## 2.6.0 - 2026-10-18

### Features

- Add oauth().register, dynamic client registration ([`6a27a1b`](https://github.com/internetdata/sdk-java/commit/6a27a1b9607105b20e92ce42548d285a10f183f4))

### Fixes

- Refuse a database answer member of the wrong type ([`6be411a`](https://github.com/internetdata/sdk-java/commit/6be411aca21b3ab7f2ce2d1c78f677e6320c1eb7))
- Re-pin the spec to 2026.10.18: client_id_issued_at is int64 ([`057370f`](https://github.com/internetdata/sdk-java/commit/057370f2f3a4ab825823e661999cb33d61064b32))

## 2.5.0 - 2026-10-17

### Features

- Re-pin the spec to 2026.10.16: dynamic client registration ([`2fceb71`](https://github.com/internetdata/sdk-java/commit/2fceb718361dcd0ff5106821593ba4f47dc04f53))

## 2.4.7 - 2026-10-16

### Fixes

- Re-pin the spec to 2026.10.15: three descriptions in US spelling ([`c1f29cf`](https://github.com/internetdata/sdk-java/commit/c1f29cf8948a54cbb498d1f1159c5e8dcb4c1253))

## 2.4.6 - 2026-10-14

### Fixes

- Refuse a database entry without a member the spec requires ([`2868229`](https://github.com/internetdata/sdk-java/commit/2868229b492bd2e9b6f88f68cb5c851f0312bb14))

## 2.4.5 - 2026-10-13

### Fixes

- Re-pin the spec to 2026.10.13: Open databases come with a license ([`3cb7e90`](https://github.com/internetdata/sdk-java/commit/3cb7e90f8f4f8119646ea0f632c190c0597d1e75))
- Trim the API key, and refuse one holding a control character ([`e166033`](https://github.com/internetdata/sdk-java/commit/e1660338a86bebcfb7426ddd1444fa646d0e9b46))
- Retry {} from list and downloads as a server error with its status ([`ac68297`](https://github.com/internetdata/sdk-java/commit/ac682971271a900c6ba49e8e868a53e347a88c6b))

## 2.4.4 - 2026-10-11

### Fixes

- Retry a 200 the call cannot read, carrying its status ([`2449f83`](https://github.com/internetdata/sdk-java/commit/2449f835dccf8d8dddbc53b938220f0d18e1129a))

## 2.4.3 - 2026-10-11

### Fixes

- Read Retry-After as digits or an RFC 9110 date in GMT ([`5225044`](https://github.com/internetdata/sdk-java/commit/5225044240ed6c27be61de10d1d562c24e84751e))

## 2.4.2 - 2026-10-10

### Fixes

- Re-pin the spec to 2026.10.09: rotating a key needs apikeys.reveal ([`f999c7d`](https://github.com/internetdata/sdk-java/commit/f999c7d44bc4299688e2a8c3683bba43fa1f6549))

## 2.4.1 - 2026-10-10

### Fixes

- Publish to Maven Central, which refused 2.4.0: release on Maven 3.9 ([`f16bbf9`](https://github.com/internetdata/sdk-java/commit/f16bbf9b5729b328cc143dff7c2dcc53f0c6ba99))

## 2.4.0 - 2026-10-09

### Features

- Re-pin the spec to 2026.10.08, adding the Open databases' open flag ([`6b4ff3d`](https://github.com/internetdata/sdk-java/commit/6b4ff3d282eca9369b836636b3f028cef6ff3aa6))

## 2.3.2 - 2026-10-04

### Fixes

- Re-pin the spec to 2026.10.03: metadata needs no license ([`9254897`](https://github.com/internetdata/sdk-java/commit/92548972c6cddb0aa8ef8d520801f5593de7a0c9))

## 2.3.1 - 2026-10-01

### Fixes

- Require jackson-databind 2.22.3, which fixes two advisories ([`73f9012`](https://github.com/internetdata/sdk-java/commit/73f9012e440040c5732faacafe2f3c354e33aaf2))
- Wait out a Retry-After too long to count on the backoff ([`6e811e8`](https://github.com/internetdata/sdk-java/commit/6e811e8f7e0bd3d0c8c39cbf86bb061a29b26258))
- Never sleep the device poll past its deadline ([`55714c6`](https://github.com/internetdata/sdk-java/commit/55714c60f1457fc53055f971b2024c007bb6d7f7))

## 2.3.0 - 2026-09-29

### Features

- Add the authorization code sign-in, with PKCE ([`79277cb`](https://github.com/internetdata/sdk-java/commit/79277cb9ddc6d90477a09d183dfc001ef133077a))

## 2.2.0 - 2026-09-27

### Features

- Re-pin the spec to 2026.09.26, adding its evaluation-sample fields ([`124ab74`](https://github.com/internetdata/sdk-java/commit/124ab748f626ae01cd4956108bd5bcd788f040de))

## 2.1.1 - 2026-09-22

### Fixes

- Stop explaining in the docs how a private database is hidden ([`ce5fef6`](https://github.com/internetdata/sdk-java/commit/ce5fef6beb5f5932d202003ea0230cae80cac76e))
