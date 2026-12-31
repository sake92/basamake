// A script with arguments parsed by hand. Try: --name Ada --shout
val name = args.sliding(2).collectFirst { case Array("--name", value) => value }.getOrElse("World")
val greeting = s"Hello, $name!"

println(if (args.contains("--shout")) greeting.toUpperCase else greeting)
