package relay.account

import mockwebserver3.MockResponse

fun reply(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).build()
